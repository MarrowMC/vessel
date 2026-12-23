package com.marrow.hostcore;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.Objects;

/**
 * Dirty-tracked offscreen HUD framebuffer compositor for Vessel.
 *
 * <p>Captures the vanilla HUD into an {@code RGBA8} offscreen texture when the
 * primitive {@link HudStateKey} fingerprint changes, is invalidated, is resized,
 * or ages past its configured refresh threshold. On steady frames, the bridge
 * skips calling the vanilla HUD renderer and composites the cached texture onto
 * the active host framebuffer in a single quad draw using {@code GL_NEAREST}
 * sampling for 1:1 pixel accuracy.
 *
 * <p>Pure Java 8 with zero compile-time references to OpenGL bindings,
 * Minecraft classes, or external mod loaders. All rendering methods must be
 * invoked on the active OpenGL context thread.
 */
public final class VesselHudCacheBridge {

    // -----------------------------------------------------------------------
    // Dimension and refresh defaults
    // -----------------------------------------------------------------------

    /** Minimum permitted offscreen HUD framebuffer dimension in pixels. */
    public static final int MIN_FBO_DIM = 1;

    /** Maximum permitted offscreen HUD framebuffer dimension in pixels. */
    public static final int MAX_FBO_DIM = 8192;

    /** Default maximum consecutive cached frames when no animated sprite is present ({@code 0} = event-driven). */
    public static final int DEFAULT_MAX_STALE_FRAMES = 0;

    /** Default maximum consecutive cached frames when an animated sprite is present. */
    public static final int DEFAULT_ANIMATED_MAX_STALE_FRAMES = 10;

    /** Number of slots in the vanilla player hotbar. */
    public static final int HOTBAR_SLOT_COUNT = 9;

    /** Maximum number of draw buffers saved individually for indexed blend state. */
    private static final int MAX_INDEXED_BLEND_BUFFERS = 64;

    // -----------------------------------------------------------------------
    // OpenGL constants (zero compile-time org.lwjgl.* dependency)
    // -----------------------------------------------------------------------

    /** {@code GL_FALSE}. */
    public static final int GL_FALSE = 0;
    /** {@code GL_TRUE}. */
    public static final int GL_TRUE = 1;
    /** {@code GL_ZERO}. */
    public static final int GL_ZERO = 0;
    /** {@code GL_ONE}. */
    public static final int GL_ONE = 1;
    /** {@code GL_TRIANGLES}. */
    public static final int GL_TRIANGLES = 0x0004;
    /** {@code GL_QUADS}. */
    public static final int GL_QUADS = 0x0007;
    /** {@code GL_DEPTH_BUFFER_BIT}. */
    public static final int GL_DEPTH_BUFFER_BIT = ShaderGbufferBridge.GL_DEPTH_BUFFER_BIT;
    /** {@code GL_COLOR_BUFFER_BIT}. */
    public static final int GL_COLOR_BUFFER_BIT = 0x4000;
    /** {@code GL_SRC_ALPHA}. */
    public static final int GL_SRC_ALPHA = 0x0302;
    /** {@code GL_ONE_MINUS_SRC_ALPHA}. */
    public static final int GL_ONE_MINUS_SRC_ALPHA = 0x0303;
    /** {@code GL_CULL_FACE}. */
    public static final int GL_CULL_FACE = 0x0B44;
    /** {@code GL_LIGHTING}. */
    public static final int GL_LIGHTING = 0x0B50;
    /** {@code GL_DEPTH_TEST}. */
    public static final int GL_DEPTH_TEST = 0x0B71;
    /** {@code GL_DEPTH_WRITEMASK}. */
    public static final int GL_DEPTH_WRITEMASK = 0x0B72;
    /** {@code GL_CURRENT_COLOR}. */
    public static final int GL_CURRENT_COLOR = 0x0B00;
    /** {@code GL_MATRIX_MODE}. */
    public static final int GL_MATRIX_MODE = 0x0BA0;
    /** {@code GL_VIEWPORT}. */
    public static final int GL_VIEWPORT = ShaderGbufferBridge.GL_VIEWPORT;
    /** {@code GL_ALPHA_TEST}. */
    public static final int GL_ALPHA_TEST = 0x0BC0;
    /** {@code GL_BLEND_DST}. */
    public static final int GL_BLEND_DST = 0x0BE0;
    /** {@code GL_BLEND_SRC}. */
    public static final int GL_BLEND_SRC = 0x0BE1;
    /** {@code GL_BLEND}. */
    public static final int GL_BLEND = 0x0BE2;
    /** {@code GL_SCISSOR_BOX}. */
    public static final int GL_SCISSOR_BOX = 0x0C10;
    /** {@code GL_SCISSOR_TEST}. */
    public static final int GL_SCISSOR_TEST = 0x0C11;
    /** {@code GL_COLOR_CLEAR_VALUE}. */
    public static final int GL_COLOR_CLEAR_VALUE = 0x0C22;
    /** {@code GL_COLOR_WRITEMASK}. */
    public static final int GL_COLOR_WRITEMASK = 0x0C23;
    /** {@code GL_TEXTURE_2D}. */
    public static final int GL_TEXTURE_2D = ShaderGbufferBridge.GL_TEXTURE_2D;
    /** {@code GL_UNSIGNED_BYTE}. */
    public static final int GL_UNSIGNED_BYTE = 0x1401;
    /** {@code GL_MODELVIEW}. */
    public static final int GL_MODELVIEW = 0x1700;
    /** {@code GL_PROJECTION}. */
    public static final int GL_PROJECTION = 0x1701;
    /** {@code GL_RGBA}. */
    public static final int GL_RGBA = 0x1908;
    /** {@code GL_NEAREST}. */
    public static final int GL_NEAREST = ShaderGbufferBridge.GL_NEAREST;
    /** {@code GL_TEXTURE_MAG_FILTER}. */
    public static final int GL_TEXTURE_MAG_FILTER = 0x2800;
    /** {@code GL_TEXTURE_MIN_FILTER}. */
    public static final int GL_TEXTURE_MIN_FILTER = 0x2801;
    /** {@code GL_TEXTURE_WRAP_S}. */
    public static final int GL_TEXTURE_WRAP_S = 0x2802;
    /** {@code GL_TEXTURE_WRAP_T}. */
    public static final int GL_TEXTURE_WRAP_T = 0x2803;
    /** {@code GL_RGBA8}. */
    public static final int GL_RGBA8 = 0x8058;
    /** {@code GL_TEXTURE_BINDING_2D}. */
    public static final int GL_TEXTURE_BINDING_2D = 0x8069;
    /** {@code GL_BLEND_DST_RGB}. */
    public static final int GL_BLEND_DST_RGB = 0x80C8;
    /** {@code GL_BLEND_SRC_RGB}. */
    public static final int GL_BLEND_SRC_RGB = 0x80C9;
    /** {@code GL_BLEND_DST_ALPHA}. */
    public static final int GL_BLEND_DST_ALPHA = 0x80CA;
    /** {@code GL_BLEND_SRC_ALPHA}. */
    public static final int GL_BLEND_SRC_ALPHA = 0x80CB;
    /** {@code GL_CLAMP_TO_EDGE}. */
    public static final int GL_CLAMP_TO_EDGE = 0x812F;
    /** {@code GL_TEXTURE0}. */
    public static final int GL_TEXTURE0 = ShaderGbufferBridge.GL_TEXTURE0;
    /** {@code GL_ACTIVE_TEXTURE}. */
    public static final int GL_ACTIVE_TEXTURE = 0x84E0;
    /** {@code GL_VERTEX_ARRAY_BINDING}. */
    public static final int GL_VERTEX_ARRAY_BINDING = 0x85B5;
    /** {@code GL_MAX_DRAW_BUFFERS}. */
    public static final int GL_MAX_DRAW_BUFFERS = ShaderGbufferBridge.GL_MAX_DRAW_BUFFERS;
    /** {@code GL_SAMPLER_BINDING}. */
    public static final int GL_SAMPLER_BINDING = 0x8919;
    /** {@code GL_FRAGMENT_SHADER}. */
    public static final int GL_FRAGMENT_SHADER = 0x8B30;
    /** {@code GL_VERTEX_SHADER}. */
    public static final int GL_VERTEX_SHADER = 0x8B31;
    /** {@code GL_COMPILE_STATUS}. */
    public static final int GL_COMPILE_STATUS = 0x8B81;
    /** {@code GL_LINK_STATUS}. */
    public static final int GL_LINK_STATUS = 0x8B82;
    /** {@code GL_CURRENT_PROGRAM}. */
    public static final int GL_CURRENT_PROGRAM = ShaderGbufferBridge.GL_CURRENT_PROGRAM;
    /** {@code GL_FRAMEBUFFER_BINDING} (alias of {@link #GL_DRAW_FRAMEBUFFER_BINDING}). */
    public static final int GL_FRAMEBUFFER_BINDING = ShaderGbufferBridge.GL_FRAMEBUFFER_BINDING;
    /** {@code GL_DRAW_FRAMEBUFFER_BINDING}. */
    public static final int GL_DRAW_FRAMEBUFFER_BINDING = ShaderGbufferBridge.GL_DRAW_FRAMEBUFFER_BINDING;
    /** {@code GL_READ_FRAMEBUFFER}. */
    public static final int GL_READ_FRAMEBUFFER = ShaderGbufferBridge.GL_READ_FRAMEBUFFER;
    /** {@code GL_DRAW_FRAMEBUFFER}. */
    public static final int GL_DRAW_FRAMEBUFFER = ShaderGbufferBridge.GL_DRAW_FRAMEBUFFER;
    /** {@code GL_READ_FRAMEBUFFER_BINDING}. */
    public static final int GL_READ_FRAMEBUFFER_BINDING = ShaderGbufferBridge.GL_READ_FRAMEBUFFER_BINDING;
    /** {@code GL_FRAMEBUFFER_COMPLETE}. */
    public static final int GL_FRAMEBUFFER_COMPLETE = 0x8CD5;
    /** {@code GL_COLOR_ATTACHMENT0}. */
    public static final int GL_COLOR_ATTACHMENT0 = ShaderGbufferBridge.GL_COLOR_ATTACHMENT0;
    /** {@code GL_FRAMEBUFFER}. */
    public static final int GL_FRAMEBUFFER = ShaderGbufferBridge.GL_FRAMEBUFFER;

    private static final long HASH_SEED = 0x9E3779B97F4A7C15L;

    // -----------------------------------------------------------------------
    // BlendMode, BypassReason, Outcome
    // -----------------------------------------------------------------------

    /** Blend function used when compositing the cached HUD texture onto the host framebuffer. */
    public enum BlendMode {
        /** Premultiplied alpha ({@code GL_ONE, GL_ONE_MINUS_SRC_ALPHA}). */
        PREMULTIPLIED_ALPHA(GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA),
        /** Straight alpha RGB with Porter-Duff alpha ({@code GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA}). */
        STRAIGHT_ALPHA(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);

        private final int srcRgb;
        private final int dstRgb;
        private final int srcAlpha;
        private final int dstAlpha;

        BlendMode(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
            this.srcRgb = srcRgb;
            this.dstRgb = dstRgb;
            this.srcAlpha = srcAlpha;
            this.dstAlpha = dstAlpha;
        }

        /** Source RGB blend factor. */
        public int srcFactor() {
            return srcRgb;
        }

        /** Destination RGB blend factor. */
        public int dstFactor() {
            return dstRgb;
        }

        /** Source alpha blend factor. */
        public int srcAlphaFactor() {
            return srcAlpha;
        }

        /** Destination alpha blend factor. */
        public int dstAlphaFactor() {
            return dstAlpha;
        }
    }

    /** Reason why a frame bypassed the offscreen HUD cache (or {@link #NONE} when cacheable). */
    public enum BypassReason {
        /** Frame is eligible for offscreen HUD caching. */
        NONE,
        /** HUD is hidden; skip rendering the HUD completely. */
        HIDE_GUI,
        /** Bridge is disabled via {@link #setEnabled(boolean)}. */
        DISABLED,
        /** An interactive screen is open over the HUD. */
        SCREEN_OPEN,
        /** Debug overlay (F3) is open. */
        DEBUG_OVERLAY_OPEN,
        /** Chat input or expanded chat is open. */
        CHAT_OPEN,
        /** Player is inside a portal overlay animation. */
        IN_PORTAL,
        /** Damage hit flash overlay is active. */
        HIT_FLASH_ACTIVE,
        /** Width or height is less than {@link #MIN_FBO_DIM}. */
        INVALID_DIMENSIONS,
        /** Width or height exceeds the configured maximum framebuffer dimension. */
        MAX_FBO_DIM_EXCEEDED,
        /** No {@link HudGl} binding was supplied. */
        GL_UNAVAILABLE,
        /** {@link #executeHud} was invoked re-entrantly from inside a HUD draw callback. */
        REENTRANT;

        /** Returns {@code true} if the cache must be bypassed on this frame. */
        public boolean isBypass() {
            return this != NONE;
        }

        /** Returns {@code true} if the HUD must be skipped completely without drawing. */
        public boolean shouldSkipHud() {
            return this == HIDE_GUI;
        }

        /** Returns {@code true} if the caller should invoke the vanilla HUD directly. */
        public boolean shouldRenderDirectly() {
            return this != NONE && this != HIDE_GUI;
        }
    }

    /** Execution outcome returned by {@link #executeHud(HudStateKey, HudGl, Runnable)}. */
    public enum Outcome {
        /** Cached texture was composited directly without running the vanilla HUD callback. */
        CACHE_HIT,
        /** Offscreen HUD target was redrawn and then composited onto the host framebuffer. */
        CACHE_MISS,
        /** Cache was bypassed and the vanilla HUD callback ran directly on the host framebuffer. */
        BYPASSED,
        /** HUD was hidden ({@link HudStateKey#hideGui}) and neither drawn nor composited. */
        SKIPPED_HIDDEN;

        /** Returns {@code true} for {@link #CACHE_HIT}. */
        public boolean isCacheHit() {
            return this == CACHE_HIT;
        }

        /** Returns {@code true} for {@link #CACHE_MISS}. */
        public boolean isCacheMiss() {
            return this == CACHE_MISS;
        }

        /** Returns {@code true} for {@link #BYPASSED} or {@link #SKIPPED_HIDDEN}. */
        public boolean isBypassed() {
            return this == BYPASSED || this == SKIPPED_HIDDEN;
        }

        /** Returns {@code true} when the vanilla HUD callback executed. */
        public boolean didDrawVanillaHud() {
            return this == CACHE_MISS || this == BYPASSED;
        }

        /** Returns {@code true} when the cached HUD quad was composited onto the host framebuffer. */
        public boolean didComposite() {
            return this == CACHE_HIT || this == CACHE_MISS;
        }
    }

    // -----------------------------------------------------------------------
    // HudStateKey (zero-alloc primitive dirty fingerprint)
    // -----------------------------------------------------------------------

    /**
     * Mutable, zero-allocation primitive fingerprint describing all vanilla HUD state.
     *
     * <p>Callers should reuse a single instance per frame on the render thread, populate
     * fields directly or via the helper setters, and pass it to
     * {@link VesselHudCacheBridge#executeHud(HudStateKey, HudGl, Runnable)}.
     */
    public static final class HudStateKey {
        /** Framebuffer width in pixels. */
        public int width;
        /** Framebuffer height in pixels. */
        public int height;
        /** Effective integer GUI scale factor. */
        public int guiScale;
        /** {@code true} when HUD rendering is hidden (F1). */
        public boolean hideGui;
        /** {@code true} when a GUI screen is open. */
        public boolean screenOpen;
        /** Player health encoded as IEEE-754 float bits. */
        public int healthBits;
        /** Player absorption encoded as IEEE-754 float bits. */
        public int absorptionBits;
        /** Player maximum health encoded as IEEE-754 float bits. */
        public int maxHealthBits;
        /** Player food level (0..20). */
        public int foodLevel;
        /** Player air supply ticks. */
        public int airSupply;
        /** Player armor value. */
        public int armorValue;
        /** Player experience level. */
        public int xpLevel;
        /** Player experience bar progress encoded as IEEE-754 float bits. */
        public int xpProgressBits;
        /** Currently selected hotbar slot index (0..8). */
        public int selectedSlot;
        /** 64-bit fingerprint of all 9 hotbar slots (item, count, damage, glint/enchant). */
        public long hotbarItemsHash;
        /** 64-bit fingerprint of the offhand slot item. */
        public long offhandHash;
        /** 64-bit fingerprint of active boss bars. */
        public long bossBarHash;
        /** 64-bit fingerprint of the visible scoreboard sidebar. */
        public long scoreboardHash;
        /** 64-bit fingerprint of visible subtitles. */
        public long subtitleHash;
        /** 64-bit fingerprint of visible status effect icons and timers. */
        public long statusEffectsHash;
        /** {@code true} when an action-bar overlay message is fading or visible. */
        public boolean overlayMessageActive;
        /** {@code true} when the chat overlay or input box is open. */
        public boolean chatOpen;
        /** {@code true} when the debug overlay (F3) is open. */
        public boolean debugOverlayOpen;
        /** {@code true} when the damage hit flash is active. */
        public boolean hitFlashActive;
        /** {@code true} when the player camera is submerged in water. */
        public boolean inWater;
        /** {@code true} when the player is inside a portal overlay. */
        public boolean inPortal;
        /** Brightness/gamma setting encoded as IEEE-754 float bits. */
        public int gammaBits;
        /** {@code true} when a visible hotbar or HUD sprite animates across frames (e.g. compass, clock, glint). */
        public boolean animatedSpritePresent;

        /** Creates a zero-initialized HUD state key. */
        public HudStateKey() {
        }

        /** Sets {@link #width} and {@link #height} in pixels and returns {@code this}. */
        public HudStateKey setSize(int width, int height) {
            this.width = width;
            this.height = height;
            return this;
        }

        /** Sets {@link #healthBits} from a canonicalized float and returns {@code this}. */
        public HudStateKey setHealth(float health) {
            this.healthBits = canonicalFloatBits(health);
            return this;
        }

        /** Sets {@link #absorptionBits} from a canonicalized float and returns {@code this}. */
        public HudStateKey setAbsorption(float absorption) {
            this.absorptionBits = canonicalFloatBits(absorption);
            return this;
        }

        /** Sets {@link #maxHealthBits} from a canonicalized float and returns {@code this}. */
        public HudStateKey setMaxHealth(float maxHealth) {
            this.maxHealthBits = canonicalFloatBits(maxHealth);
            return this;
        }

        /** Sets {@link #xpProgressBits} from a canonicalized float and returns {@code this}. */
        public HudStateKey setXpProgress(float xpProgress) {
            this.xpProgressBits = canonicalFloatBits(xpProgress);
            return this;
        }

        /** Sets {@link #gammaBits} from a canonicalized float and returns {@code this}. */
        public HudStateKey setGamma(float gamma) {
            this.gammaBits = canonicalFloatBits(gamma);
            return this;
        }

        /**
         * Evaluates the key's bypass condition assuming the bridge is enabled,
         * {@code gl} is available, and {@link VesselHudCacheBridge#MAX_FBO_DIM} applies.
         */
        public BypassReason bypassReason() {
            return bypassReason(true, true, MAX_FBO_DIM);
        }

        /**
         * Evaluates the bypass condition for this key given the enabled flag,
         * GL availability, and maximum framebuffer dimension.
         */
        public BypassReason bypassReason(boolean enabled, boolean glAvailable, int maxFboDim) {
            return evaluateBypassReason(this, enabled, glAvailable, maxFboDim, false);
        }

        /** Copies all fields from {@code other} into this instance without allocating. */
        public void copyFrom(HudStateKey other) {
            Objects.requireNonNull(other, "other");
            this.width = other.width;
            this.height = other.height;
            this.guiScale = other.guiScale;
            this.hideGui = other.hideGui;
            this.screenOpen = other.screenOpen;
            this.healthBits = other.healthBits;
            this.absorptionBits = other.absorptionBits;
            this.maxHealthBits = other.maxHealthBits;
            this.foodLevel = other.foodLevel;
            this.airSupply = other.airSupply;
            this.armorValue = other.armorValue;
            this.xpLevel = other.xpLevel;
            this.xpProgressBits = other.xpProgressBits;
            this.selectedSlot = other.selectedSlot;
            this.hotbarItemsHash = other.hotbarItemsHash;
            this.offhandHash = other.offhandHash;
            this.bossBarHash = other.bossBarHash;
            this.scoreboardHash = other.scoreboardHash;
            this.subtitleHash = other.subtitleHash;
            this.statusEffectsHash = other.statusEffectsHash;
            this.overlayMessageActive = other.overlayMessageActive;
            this.chatOpen = other.chatOpen;
            this.debugOverlayOpen = other.debugOverlayOpen;
            this.hitFlashActive = other.hitFlashActive;
            this.inWater = other.inWater;
            this.inPortal = other.inPortal;
            this.gammaBits = other.gammaBits;
            this.animatedSpritePresent = other.animatedSpritePresent;
        }

        /** Returns a newly allocated copy of this key (for diagnostics and tests). */
        public HudStateKey copy() {
            HudStateKey out = new HudStateKey();
            out.copyFrom(this);
            return out;
        }

        /** Resets all fields to zero or {@code false}. */
        public void reset() {
            this.width = 0;
            this.height = 0;
            this.guiScale = 0;
            this.hideGui = false;
            this.screenOpen = false;
            this.healthBits = 0;
            this.absorptionBits = 0;
            this.maxHealthBits = 0;
            this.foodLevel = 0;
            this.airSupply = 0;
            this.armorValue = 0;
            this.xpLevel = 0;
            this.xpProgressBits = 0;
            this.selectedSlot = 0;
            this.hotbarItemsHash = 0L;
            this.offhandHash = 0L;
            this.bossBarHash = 0L;
            this.scoreboardHash = 0L;
            this.subtitleHash = 0L;
            this.statusEffectsHash = 0L;
            this.overlayMessageActive = false;
            this.chatOpen = false;
            this.debugOverlayOpen = false;
            this.hitFlashActive = false;
            this.inWater = false;
            this.inPortal = false;
            this.gammaBits = 0;
            this.animatedSpritePresent = false;
        }

        /** Returns {@code true} if every field matches {@code other} without allocating. */
        public boolean equalsKey(HudStateKey other) {
            if (this == other) {
                return true;
            }
            if (other == null) {
                return false;
            }
            return this.width == other.width
                    && this.height == other.height
                    && this.guiScale == other.guiScale
                    && this.hideGui == other.hideGui
                    && this.screenOpen == other.screenOpen
                    && this.healthBits == other.healthBits
                    && this.absorptionBits == other.absorptionBits
                    && this.maxHealthBits == other.maxHealthBits
                    && this.foodLevel == other.foodLevel
                    && this.airSupply == other.airSupply
                    && this.armorValue == other.armorValue
                    && this.xpLevel == other.xpLevel
                    && this.xpProgressBits == other.xpProgressBits
                    && this.selectedSlot == other.selectedSlot
                    && this.hotbarItemsHash == other.hotbarItemsHash
                    && this.offhandHash == other.offhandHash
                    && this.bossBarHash == other.bossBarHash
                    && this.scoreboardHash == other.scoreboardHash
                    && this.subtitleHash == other.subtitleHash
                    && this.statusEffectsHash == other.statusEffectsHash
                    && this.overlayMessageActive == other.overlayMessageActive
                    && this.chatOpen == other.chatOpen
                    && this.debugOverlayOpen == other.debugOverlayOpen
                    && this.hitFlashActive == other.hitFlashActive
                    && this.inWater == other.inWater
                    && this.inPortal == other.inPortal
                    && this.gammaBits == other.gammaBits
                    && this.animatedSpritePresent == other.animatedSpritePresent;
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof HudStateKey && equalsKey((HudStateKey) obj);
        }

        @Override
        public int hashCode() {
            int h = width;
            h = 31 * h + height;
            h = 31 * h + guiScale;
            h = 31 * h + healthBits;
            h = 31 * h + absorptionBits;
            h = 31 * h + maxHealthBits;
            h = 31 * h + foodLevel;
            h = 31 * h + airSupply;
            h = 31 * h + armorValue;
            h = 31 * h + xpLevel;
            h = 31 * h + xpProgressBits;
            h = 31 * h + selectedSlot;
            h = 31 * h + Long.hashCode(hotbarItemsHash);
            h = 31 * h + Long.hashCode(offhandHash);
            h = 31 * h + Long.hashCode(bossBarHash);
            h = 31 * h + Long.hashCode(scoreboardHash);
            h = 31 * h + Long.hashCode(subtitleHash);
            h = 31 * h + Long.hashCode(statusEffectsHash);
            h = 31 * h + gammaBits;
            int flags = (hideGui ? 1 : 0)
                    | (screenOpen ? 2 : 0)
                    | (overlayMessageActive ? 4 : 0)
                    | (chatOpen ? 8 : 0)
                    | (debugOverlayOpen ? 16 : 0)
                    | (hitFlashActive ? 32 : 0)
                    | (inWater ? 64 : 0)
                    | (inPortal ? 128 : 0)
                    | (animatedSpritePresent ? 256 : 0);
            return 31 * h + flags;
        }
    }

    // -----------------------------------------------------------------------
    // Hotbar hashing helpers (zero-alloc)
    // -----------------------------------------------------------------------

    /** Mixes a 64-bit value into a running fingerprint using SplitMix64 avalanche. */
    public static long mixHash64(long acc, long value) {
        long z = (acc ^ value) + HASH_SEED;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /** Folds a single hotbar slot (index, item ID, count, damage, glint/enchant) into {@code acc}. */
    public static long hashHotbarSlot(
            long acc, int slotIndex, int itemId, int count, int damage, boolean enchanted) {
        long packedA = ((long) slotIndex << 32) | (itemId & 0xFFFFFFFFL);
        long packedB = ((long) count << 32) | (damage & 0xFFFFFFFFL);
        long mixed = mixHash64(mixHash64(acc, packedA), packedB);
        return mixHash64(mixed, enchanted ? 1L : 0L);
    }

    /** Computes a deterministic 64-bit hash across all 9 vanilla hotbar slots. */
    public static long hashHotbar(int[] itemIds, int[] counts, int[] damages, boolean[] enchanted) {
        Objects.requireNonNull(itemIds, "itemIds");
        Objects.requireNonNull(counts, "counts");
        Objects.requireNonNull(damages, "damages");
        Objects.requireNonNull(enchanted, "enchanted");
        if (itemIds.length < HOTBAR_SLOT_COUNT
                || counts.length < HOTBAR_SLOT_COUNT
                || damages.length < HOTBAR_SLOT_COUNT
                || enchanted.length < HOTBAR_SLOT_COUNT) {
            throw new IllegalArgumentException("Hotbar arrays must have length >= " + HOTBAR_SLOT_COUNT);
        }
        long acc = HASH_SEED;
        for (int i = 0; i < HOTBAR_SLOT_COUNT; i++) {
            acc = hashHotbarSlot(acc, i, itemIds[i], counts[i], damages[i], enchanted[i]);
        }
        return acc;
    }

    // -----------------------------------------------------------------------
    // HudCacheStats (immutable snapshot)
    // -----------------------------------------------------------------------

    /** Immutable counter snapshot reported by {@link VesselHudCacheBridge#stats()}. */
    public static final class HudCacheStats {
        /** Number of frames served from the cached HUD texture. */
        public final long hits;
        /** Number of frames that redrew the offscreen HUD texture. */
        public final long misses;
        /** Number of frames that bypassed caching (including hidden-HUD frames). */
        public final long bypasses;
        /** Number of times an existing HUD target was recreated for a new size. */
        public final long resizes;
        /** Number of explicit invalidations (reload, world unload, resize, or manual). */
        public final long invalidations;
        /** Subset of {@link #bypasses} where {@link HudStateKey#hideGui} skipped drawing. */
        public final long skippedHidden;
        /** Total number of offscreen HUD target allocations performed. */
        public final long creates;

        /** Creates an immutable stats snapshot. */
        public HudCacheStats(
                long hits,
                long misses,
                long bypasses,
                long resizes,
                long invalidations,
                long skippedHidden,
                long creates) {
            this.hits = hits;
            this.misses = misses;
            this.bypasses = bypasses;
            this.resizes = resizes;
            this.invalidations = invalidations;
            this.skippedHidden = skippedHidden;
            this.creates = creates;
        }

        /** Number of cache hits. */
        public long hits() {
            return hits;
        }

        /** Number of cache misses. */
        public long misses() {
            return misses;
        }

        /** Number of bypassed frames (including skipped hidden frames). */
        public long bypasses() {
            return bypasses;
        }

        /** Number of FBO target resizes. */
        public long resizes() {
            return resizes;
        }

        /** Number of invalidations. */
        public long invalidations() {
            return invalidations;
        }

        /** Number of hidden-HUD skipped frames. */
        public long skippedHidden() {
            return skippedHidden;
        }

        /** Total number of offscreen target allocations. */
        public long creates() {
            return creates;
        }

        /** Total frames seen ({@code hits + misses + bypasses}). */
        public long totalFrames() {
            return hits + misses + bypasses;
        }

        /**
         * Cache hit rate across non-bypassed frames: {@code hits / (hits + misses)},
         * or {@code 0.0} when no cacheable frames have been executed.
         */
        public double hitRate() {
            long attempts = hits + misses;
            return attempts == 0L ? 0.0 : (double) hits / (double) attempts;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof HudCacheStats)) {
                return false;
            }
            HudCacheStats other = (HudCacheStats) obj;
            return hits == other.hits
                    && misses == other.misses
                    && bypasses == other.bypasses
                    && resizes == other.resizes
                    && invalidations == other.invalidations
                    && skippedHidden == other.skippedHidden
                    && creates == other.creates;
        }

        @Override
        public int hashCode() {
            int h = Long.hashCode(hits);
            h = 31 * h + Long.hashCode(misses);
            h = 31 * h + Long.hashCode(bypasses);
            h = 31 * h + Long.hashCode(resizes);
            h = 31 * h + Long.hashCode(invalidations);
            h = 31 * h + Long.hashCode(skippedHidden);
            return 31 * h + Long.hashCode(creates);
        }

        @Override
        public String toString() {
            return "HudCacheStats{hits=" + hits
                    + ", misses=" + misses
                    + ", bypasses=" + bypasses
                    + ", resizes=" + resizes
                    + ", invalidations=" + invalidations
                    + ", skippedHidden=" + skippedHidden
                    + ", creates=" + creates
                    + ", hitRate=" + hitRate()
                    + "}";
        }
    }

    // -----------------------------------------------------------------------
    // HudTarget (offscreen FBO + RGBA8 texture lifecycle)
    // -----------------------------------------------------------------------

    /**
     * Owns the offscreen OpenGL framebuffer and {@code RGBA8} color texture used to
     * cache the rendered HUD. Handles partial-allocation cleanup, safe resize
     * recreation, and idempotent destruction.
     */
    public static final class HudTarget {
        private int framebuffer;
        private int colorTexture;
        private int width;
        private int height;
        private boolean valid;
        private long createCount;
        private long resizeCount;

        /** Creates an empty, unallocated target. */
        public HudTarget() {
        }

        /** Returns the OpenGL framebuffer handle, or {@code 0} when unallocated. */
        public int framebuffer() {
            return framebuffer;
        }

        /** Returns the OpenGL color texture handle, or {@code 0} when unallocated. */
        public int colorTexture() {
            return colorTexture;
        }

        /** Returns the allocated width in pixels, or {@code 0} when unallocated. */
        public int width() {
            return width;
        }

        /** Returns the allocated height in pixels, or {@code 0} when unallocated. */
        public int height() {
            return height;
        }

        /** Returns {@code true} when both handles are allocated and complete. */
        public boolean isValid() {
            return valid && framebuffer > 0 && colorTexture > 0 && width > 0 && height > 0;
        }

        /** Returns the total number of successful allocations. */
        public long createCount() {
            return createCount;
        }

        /** Returns the number of allocations that replaced a live target of a different size. */
        public long resizeCount() {
            return resizeCount;
        }

        /**
         * Ensures the target matches {@code (width, height)}, recreating it on size change.
         *
         * <p>Throws {@link IllegalArgumentException} when {@code width} or {@code height}
         * falls outside {@code [MIN_FBO_DIM, maxFboDim]}. Returns {@code false} (and releases
         * any partially allocated handles) when GL returns {@code 0} or an incomplete FBO status.
         * Restores the caller's read/draw framebuffer bindings and texture unit 0 binding in
         * {@code finally}.
         */
        public boolean ensureSize(HudGl gl, int width, int height, int maxFboDim, HostDiagRing diag) {
            Objects.requireNonNull(gl, "gl");
            validateMaxFboDim(maxFboDim);
            validateDimensions(width, height, maxFboDim);

            if (isValid() && this.width == width && this.height == height) {
                return true;
            }

            boolean wasValid = isValid();
            int prevW = this.width;
            int prevH = this.height;

            int prevDrawFbo = gl.getInteger(GL_DRAW_FRAMEBUFFER_BINDING);
            int prevReadFbo = gl.getInteger(GL_READ_FRAMEBUFFER_BINDING);
            int prevActiveTex = gl.getInteger(GL_ACTIVE_TEXTURE);
            gl.activeTexture(GL_TEXTURE0);
            int prevTex2D = gl.getInteger(GL_TEXTURE_BINDING_2D);

            boolean ok = false;
            Throwable primary = null;
            try {
                destroy(gl);

                int tex = gl.genTexture();
                if (tex <= 0) {
                    logWarn(diag, "HUD_TEX_ALLOC_FAIL", "Failed to allocate HUD texture at " + width + "x" + height);
                    return false;
                }
                this.colorTexture = tex;

                gl.bindTexture(GL_TEXTURE_2D, tex);
                gl.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
                gl.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
                gl.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                gl.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                gl.texImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, null);

                int fbo = gl.genFramebuffer();
                if (fbo <= 0) {
                    logWarn(diag, "HUD_FBO_ALLOC_FAIL", "Failed to allocate HUD framebuffer at " + width + "x" + height);
                    return false;
                }
                this.framebuffer = fbo;

                gl.bindFramebuffer(GL_FRAMEBUFFER, fbo);
                gl.framebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
                int status = gl.checkFramebufferStatus(GL_FRAMEBUFFER);
                if (status != GL_FRAMEBUFFER_COMPLETE) {
                    logWarn(diag, "HUD_FBO_INCOMPLETE",
                            "HUD framebuffer incomplete at " + width + "x" + height
                                    + " status=0x" + Integer.toHexString(status));
                    return false;
                }

                this.width = width;
                this.height = height;
                this.valid = true;
                this.createCount++;
                if (wasValid && (prevW != width || prevH != height)) {
                    this.resizeCount++;
                }
                ok = true;
                return true;
            } catch (Throwable t) {
                primary = t;
                throw rethrowUnchecked(t);
            } finally {
                Throwable restoreFailure = null;
                if (!ok) {
                    try {
                        destroy(gl);
                    } catch (Throwable t) {
                        restoreFailure = recordRestoreFailure(diag, "HudTarget.cleanup", primary, restoreFailure, t);
                    }
                }
                try {
                    gl.activeTexture(GL_TEXTURE0);
                    gl.bindTexture(GL_TEXTURE_2D, prevTex2D);
                    gl.activeTexture(prevActiveTex);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(diag, "HudTarget.restoreTex", primary, restoreFailure, t);
                }
                try {
                    restoreReadDrawFbos(gl, prevReadFbo, prevDrawFbo, diag);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(diag, "HudTarget.restoreFbo", primary, restoreFailure, t);
                }
                if (primary == null && restoreFailure != null) {
                    throw rethrowUnchecked(restoreFailure);
                }
            }
        }

        /**
         * Deletes any allocated framebuffer and texture handles and clears all fields to zero.
         * Idempotent: repeated calls perform zero GL calls.
         */
        public void destroy(HudGl gl) {
            destroy(gl, null);
        }

        /**
         * Deletes any allocated framebuffer and texture handles and logs cleanup warnings to {@code diag}.
         */
        public void destroy(HudGl gl, HostDiagRing diag) {
            int oldFbo = this.framebuffer;
            int oldTex = this.colorTexture;
            this.framebuffer = 0;
            this.colorTexture = 0;
            this.width = 0;
            this.height = 0;
            this.valid = false;

            if (oldFbo <= 0 && oldTex <= 0) {
                return;
            }
            if (gl == null) {
                logWarn(diag, "HUD_DESTROY_NO_GL",
                        "Destroyed HudTarget handles without HudGl (fbo=" + oldFbo + ", tex=" + oldTex + ")");
                return;
            }
            Throwable first = null;
            if (oldFbo > 0) {
                try {
                    gl.deleteFramebuffer(oldFbo);
                } catch (Throwable t) {
                    first = recordRestoreFailure(diag, "HudTarget.deleteFramebuffer", null, first, t);
                }
            }
            if (oldTex > 0) {
                try {
                    gl.deleteTexture(oldTex);
                } catch (Throwable t) {
                    first = recordRestoreFailure(diag, "HudTarget.deleteTexture", null, first, t);
                }
            }
            if (first != null) {
                throw rethrowUnchecked(first);
            }
        }
    }

    // -----------------------------------------------------------------------
    // HudGl interface & reflective LWJGL 3 / LWJGL 2 bindings
    // -----------------------------------------------------------------------

    /**
     * Minimal OpenGL callback surface for offscreen HUD allocation, state save/restore,
     * and single-quad compositing. Zero compile-time {@code org.lwjgl.*} dependency.
     */
    public interface HudGl {
        /** Allocates and returns a framebuffer object name. */
        int genFramebuffer();
        /** Deletes a framebuffer object name. */
        void deleteFramebuffer(int framebuffer);
        /** Binds {@code framebuffer} to {@code target}. */
        void bindFramebuffer(int target, int framebuffer);
        /** Allocates and returns a texture object name. */
        int genTexture();
        /** Deletes a texture object name. */
        void deleteTexture(int texture);
        /** Binds {@code texture} to {@code target}. */
        void bindTexture(int target, int texture);
        /** Defines or allocates a 2D texture image ({@code data} may be {@code null}). */
        void texImage2D(
                int target,
                int level,
                int internalFormat,
                int width,
                int height,
                int border,
                int format,
                int type,
                ByteBuffer data);
        /** Sets an integer texture parameter. */
        void texParameteri(int target, int pname, int param);
        /** Attaches a 2D texture to a framebuffer attachment point. */
        void framebufferTexture2D(int target, int attachment, int textarget, int texture, int level);
        /** Returns the completeness status of the framebuffer bound to {@code target}. */
        int checkFramebufferStatus(int target);
        /** Queries a single integer state parameter. */
        int getInteger(int pname);
        /** Queries an integer vector state parameter into {@code out}. */
        void getIntegerv(int pname, int[] out);
        /** Queries a float vector state parameter into {@code out}. */
        void getFloatv(int pname, float[] out);
        /**
         * Queries a boolean vector state parameter into {@code out}.
         *
         * <p>The default fills {@link #GL_COLOR_WRITEMASK} with {@code true} so callers implementing
         * earlier {@link HudGl} contracts remain compatible.
         */
        default void getBooleanv(int pname, boolean[] out) {
            if (out != null && pname == GL_COLOR_WRITEMASK) {
                for (int i = 0; i < out.length; i++) {
                    out[i] = true;
                }
            }
        }
        /** Sets the per-channel RGBA framebuffer write mask. */
        default void colorMask(boolean r, boolean g, boolean b, boolean a) {
        }
        /** Sets the OpenGL viewport rectangle. */
        void viewport(int x, int y, int width, int height);
        /**
         * Sets the OpenGL scissor rectangle.
         *
         * <p>The default is a no-op so callers implementing earlier {@link HudGl} contracts remain
         * compatible.
         */
        default void scissor(int x, int y, int width, int height) {
        }
        /**
         * Returns {@code true} when the active OpenGL context supports all operations required for
         * offscreen HUD caching, including split read/draw framebuffer bindings.
         *
         * <p>The default returns {@code true} so callers implementing earlier {@link HudGl}
         * contracts remain compatible.
         */
        default boolean isSupported() {
            return true;
        }
        /** Sets the RGBA color used by {@link #clear(int)}. */
        void clearColor(float r, float g, float b, float a);
        /** Clears the specified buffers. */
        void clear(int mask);
        /** Returns {@code true} if the given OpenGL capability is enabled. */
        boolean isEnabled(int cap);
        /** Enables an OpenGL capability. */
        void enable(int cap);
        /** Disables an OpenGL capability. */
        void disable(int cap);
        /** Sets separate RGB and alpha blend factors. */
        void blendFuncSeparate(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha);
        /**
         * Returns {@code true} when indexed capability queries and toggles ({@link #isEnabledi},
         * {@link #enablei}, {@link #disablei}) are supported by this binding and active context.
         */
        default boolean supportsIndexedEnable() {
            return false;
        }
        /**
         * Queries whether an indexed OpenGL capability (such as {@link #GL_BLEND}) is enabled for
         * draw buffer {@code index}. Callers must check {@link #supportsIndexedEnable()} first.
         */
        default boolean isEnabledi(int cap, int index) {
            throw new UnsupportedOperationException("isEnabledi is not supported");
        }
        /**
         * Enables an indexed OpenGL capability (such as {@link #GL_BLEND}) for draw buffer
         * {@code index}. Callers must check {@link #supportsIndexedEnable()} first.
         */
        default void enablei(int cap, int index) {
            throw new UnsupportedOperationException("enablei is not supported");
        }
        /**
         * Disables an indexed OpenGL capability (such as {@link #GL_BLEND}) for draw buffer
         * {@code index}. Callers must check {@link #supportsIndexedEnable()} first.
         */
        default void disablei(int cap, int index) {
            throw new UnsupportedOperationException("disablei is not supported");
        }
        /**
         * Returns {@code true} when per-draw-buffer blend factor queries and setters
         * ({@link #getIntegeri}, {@link #blendFuncSeparatei}) are supported by this binding and
         * active context.
         */
        default boolean supportsIndexedBlendFunc() {
            return false;
        }
        /**
         * Queries an indexed integer state parameter (such as {@link #GL_BLEND_SRC_RGB}) for
         * draw buffer {@code index}. Callers must check {@link #supportsIndexedBlendFunc()} first.
         */
        default int getIntegeri(int pname, int index) {
            throw new UnsupportedOperationException("getIntegeri is not supported");
        }
        /**
         * Sets separate RGB and alpha blend factors for a single draw buffer {@code buf}.
         * Callers must check {@link #supportsIndexedBlendFunc()} first.
         */
        default void blendFuncSeparatei(int buf, int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
            throw new UnsupportedOperationException("blendFuncSeparatei is not supported");
        }
        /** Selects the active texture unit (e.g. {@link #GL_TEXTURE0}). */
        void activeTexture(int texture);
        /**
         * Composites the cached {@code texture} across {@code (0, 0, width, height)} of
         * the currently bound draw framebuffer using {@code (srcFactor, dstFactor)} blending.
         */
        void blitOrCompositeQuad(int texture, int width, int height, int srcFactor, int dstFactor);

        /**
         * Releases any internal compositing GL resources (such as shaders or VAOs).
         * Implementations must be idempotent.
         */
        default void releaseResources() {
        }

        /**
         * Binds LWJGL 3 (first for 1.21.1/26.1.2) or LWJGL 2 (first for 1.7.10) from
         * {@code loader}, or returns {@code null} when neither is available.
         */
        static HudGl bindAuto(int mcVersion, ClassLoader loader, HostDiagRing diag) {
            if (mcVersion == HostAbi.MC_1_7_10) {
                HudGl gl2 = Lwjgl2HudGl.bind(loader, diag);
                return gl2 != null ? gl2 : Lwjgl3HudGl.bind(loader, diag);
            }
            HudGl gl3 = Lwjgl3HudGl.bind(loader, diag);
            return gl3 != null ? gl3 : Lwjgl2HudGl.bind(loader, diag);
        }
    }

    /**
     * Reflective LWJGL 3 implementation of {@link HudGl} (Minecraft 1.21.1 and 26.1.2)
     * resolved once via {@link MethodHandle}. Composites using a core-profile
     * fullscreen triangle shader and an empty VAO (zero VBO allocation).
     */
    public static final class Lwjgl3HudGl implements HudGl {
        private static final int BOOL_SCRATCH_BYTES = 16;

        private static final String FULLSCREEN_VERT_SRC =
                "#version 150 core\n"
                        + "out vec2 vUv;\n"
                        + "void main() {\n"
                        + "    vec2 p = vec2((gl_VertexID & 1) * 4 - 1, (gl_VertexID & 2) * 2 - 1);\n"
                        + "    vUv = p * 0.5 + 0.5;\n"
                        + "    gl_Position = vec4(p, 0.0, 1.0);\n"
                        + "}\n";

        private static final String FULLSCREEN_FRAG_SRC =
                "#version 150 core\n"
                        + "uniform sampler2D uHudTex;\n"
                        + "in vec2 vUv;\n"
                        + "out vec4 fragColor;\n"
                        + "void main() {\n"
                        + "    fragColor = texture(uHudTex, vUv);\n"
                        + "}\n";

        private final MethodHandle glGenFramebuffers;
        private final MethodHandle glDeleteFramebuffers;
        private final MethodHandle glBindFramebuffer;
        private final MethodHandle glGenTextures;
        private final MethodHandle glDeleteTextures;
        private final MethodHandle glBindTexture;
        private final MethodHandle glTexImage2D;
        private final MethodHandle glTexParameteri;
        private final MethodHandle glFramebufferTexture2D;
        private final MethodHandle glCheckFramebufferStatus;
        private final MethodHandle glGetInteger;
        private final MethodHandle glGetIntegerv;
        private final MethodHandle glGetFloatv;
        private final MethodHandle glGetBoolean;
        private final MethodHandle glGetBooleanv;
        private final MethodHandle glViewport;
        private final MethodHandle glScissor;
        private final MethodHandle glClearColor;
        private final MethodHandle glClear;
        private final MethodHandle glIsEnabled;
        private final MethodHandle glEnable;
        private final MethodHandle glDisable;
        private final MethodHandle glDepthMask;
        private final MethodHandle glColorMask;
        private final MethodHandle glDrawArrays;
        private final MethodHandle glActiveTexture;
        private final MethodHandle glBlendFuncSeparate;
        private final MethodHandle glCreateShader;
        private final MethodHandle glShaderSource;
        private final MethodHandle glCompileShader;
        private final MethodHandle glGetShaderi;
        private final MethodHandle glGetShaderInfoLog;
        private final MethodHandle glDeleteShader;
        private final MethodHandle glCreateProgram;
        private final MethodHandle glAttachShader;
        private final MethodHandle glLinkProgram;
        private final MethodHandle glGetProgrami;
        private final MethodHandle glGetProgramInfoLog;
        private final MethodHandle glDeleteProgram;
        private final MethodHandle glUseProgram;
        private final MethodHandle glGetUniformLocation;
        private final MethodHandle glUniform1i;
        private final MethodHandle glGenVertexArrays;
        private final MethodHandle glDeleteVertexArrays;
        private final MethodHandle glBindVertexArray;
        private final MethodHandle glBindSamplerCore;
        private final MethodHandle glBindSamplerArb;
        private final IndexedBlendHandles indexedBlend;
        private final HudCapProbe capProbe;
        private final ByteBuffer boolScratch;
        private final int[] viewportScratch;
        private final boolean[] colorMaskScratch;
        private final SavedBlendState compositeBlend;
        private final HostDiagRing diag;

        private int compositeProgram;
        private int compositeVao;

        private Lwjgl3HudGl(
                MethodHandle glGenFramebuffers,
                MethodHandle glDeleteFramebuffers,
                MethodHandle glBindFramebuffer,
                MethodHandle glGenTextures,
                MethodHandle glDeleteTextures,
                MethodHandle glBindTexture,
                MethodHandle glTexImage2D,
                MethodHandle glTexParameteri,
                MethodHandle glFramebufferTexture2D,
                MethodHandle glCheckFramebufferStatus,
                MethodHandle glGetInteger,
                MethodHandle glGetIntegerv,
                MethodHandle glGetFloatv,
                MethodHandle glGetBoolean,
                MethodHandle glGetBooleanv,
                MethodHandle glViewport,
                MethodHandle glScissor,
                MethodHandle glClearColor,
                MethodHandle glClear,
                MethodHandle glIsEnabled,
                MethodHandle glEnable,
                MethodHandle glDisable,
                MethodHandle glDepthMask,
                MethodHandle glColorMask,
                MethodHandle glDrawArrays,
                MethodHandle glActiveTexture,
                MethodHandle glBlendFuncSeparate,
                MethodHandle glCreateShader,
                MethodHandle glShaderSource,
                MethodHandle glCompileShader,
                MethodHandle glGetShaderi,
                MethodHandle glGetShaderInfoLog,
                MethodHandle glDeleteShader,
                MethodHandle glCreateProgram,
                MethodHandle glAttachShader,
                MethodHandle glLinkProgram,
                MethodHandle glGetProgrami,
                MethodHandle glGetProgramInfoLog,
                MethodHandle glDeleteProgram,
                MethodHandle glUseProgram,
                MethodHandle glGetUniformLocation,
                MethodHandle glUniform1i,
                MethodHandle glGenVertexArrays,
                MethodHandle glDeleteVertexArrays,
                MethodHandle glBindVertexArray,
                MethodHandle glBindSamplerCore,
                MethodHandle glBindSamplerArb,
                IndexedBlendHandles indexedBlend,
                HudCapProbe capProbe,
                HostDiagRing diag) {
            this.glGenFramebuffers = glGenFramebuffers;
            this.glDeleteFramebuffers = glDeleteFramebuffers;
            this.glBindFramebuffer = glBindFramebuffer;
            this.glGenTextures = glGenTextures;
            this.glDeleteTextures = glDeleteTextures;
            this.glBindTexture = glBindTexture;
            this.glTexImage2D = glTexImage2D;
            this.glTexParameteri = glTexParameteri;
            this.glFramebufferTexture2D = glFramebufferTexture2D;
            this.glCheckFramebufferStatus = glCheckFramebufferStatus;
            this.glGetInteger = glGetInteger;
            this.glGetIntegerv = glGetIntegerv;
            this.glGetFloatv = glGetFloatv;
            this.glGetBoolean = glGetBoolean;
            this.glGetBooleanv = glGetBooleanv;
            this.glViewport = glViewport;
            this.glScissor = glScissor;
            this.glClearColor = glClearColor;
            this.glClear = glClear;
            this.glIsEnabled = glIsEnabled;
            this.glEnable = glEnable;
            this.glDisable = glDisable;
            this.glDepthMask = glDepthMask;
            this.glColorMask = glColorMask;
            this.glDrawArrays = glDrawArrays;
            this.glActiveTexture = glActiveTexture;
            this.glBlendFuncSeparate = glBlendFuncSeparate;
            this.glCreateShader = glCreateShader;
            this.glShaderSource = glShaderSource;
            this.glCompileShader = glCompileShader;
            this.glGetShaderi = glGetShaderi;
            this.glGetShaderInfoLog = glGetShaderInfoLog;
            this.glDeleteShader = glDeleteShader;
            this.glCreateProgram = glCreateProgram;
            this.glAttachShader = glAttachShader;
            this.glLinkProgram = glLinkProgram;
            this.glGetProgrami = glGetProgrami;
            this.glGetProgramInfoLog = glGetProgramInfoLog;
            this.glDeleteProgram = glDeleteProgram;
            this.glUseProgram = glUseProgram;
            this.glGetUniformLocation = glGetUniformLocation;
            this.glUniform1i = glUniform1i;
            this.glGenVertexArrays = glGenVertexArrays;
            this.glDeleteVertexArrays = glDeleteVertexArrays;
            this.glBindVertexArray = glBindVertexArray;
            this.glBindSamplerCore = glBindSamplerCore;
            this.glBindSamplerArb = glBindSamplerArb;
            this.indexedBlend = indexedBlend;
            this.capProbe = capProbe;
            this.boolScratch = ByteBuffer.allocateDirect(BOOL_SCRATCH_BYTES).order(ByteOrder.nativeOrder());
            this.viewportScratch = new int[4];
            this.colorMaskScratch = new boolean[4];
            this.compositeBlend = new SavedBlendState();
            this.diag = diag;
        }

        /** Binds LWJGL 3 entry points from {@code loader}, or returns {@code null} if unavailable. */
        public static Lwjgl3HudGl bind(ClassLoader loader) {
            return bind(loader, null);
        }

        /** Binds LWJGL 3 entry points from {@code loader}, logging failure when {@code diag != null}. */
        public static Lwjgl3HudGl bind(ClassLoader loader, HostDiagRing diag) {
            ClassLoader cl = loader != null ? loader : VesselHudCacheBridge.class.getClassLoader();
            try {
                Class<?> gl11 = Class.forName("org.lwjgl.opengl.GL11", false, cl);
                Class<?> gl13 = Class.forName("org.lwjgl.opengl.GL13", false, cl);
                Class<?> gl14 = Class.forName("org.lwjgl.opengl.GL14", false, cl);
                Class<?> gl20 = Class.forName("org.lwjgl.opengl.GL20", false, cl);
                Class<?> gl30 = Class.forName("org.lwjgl.opengl.GL30", false, cl);
                Class<?> gl33 = loadClassOptional("org.lwjgl.opengl.GL33", cl);
                Class<?> arbSampler = loadClassOptional("org.lwjgl.opengl.ARBSamplerObjects", cl);
                Class<?> gl40 = loadClassOptional("org.lwjgl.opengl.GL40", cl);
                Class<?> arbDrawBuffersBlend = loadClassOptional("org.lwjgl.opengl.ARBDrawBuffersBlend", cl);
                Class<?> extDrawBuffers2 = loadClassOptional("org.lwjgl.opengl.EXTDrawBuffers2", cl);
                Class<?> glClass = loadClassOptional("org.lwjgl.opengl.GL", cl);
                return bindFromClasses(
                        gl11, gl13, gl14, gl20, gl30, gl33, arbSampler,
                        gl40, arbDrawBuffersBlend, extDrawBuffers2, glClass, diag);
            } catch (ClassNotFoundException | LinkageError e) {
                logInfo(diag, "HUD_LWJGL3_UNAVAILABLE", "LWJGL 3 OpenGL classes unavailable: " + e);
                return null;
            }
        }

        static Lwjgl3HudGl bindFromClasses(
                Class<?> gl11,
                Class<?> gl13,
                Class<?> gl14,
                Class<?> gl20,
                Class<?> gl30,
                Class<?> gl33,
                Class<?> arbSampler,
                Class<?> glClass,
                HostDiagRing diag) {
            return bindFromClasses(
                    gl11, gl13, gl14, gl20, gl30, gl33, arbSampler, null, null, null, glClass, diag);
        }

        static Lwjgl3HudGl bindFromClasses(
                Class<?> gl11,
                Class<?> gl13,
                Class<?> gl14,
                Class<?> gl20,
                Class<?> gl30,
                Class<?> gl33,
                Class<?> arbSampler,
                Class<?> gl40,
                Class<?> arbDrawBuffersBlend,
                Class<?> extDrawBuffers2,
                Class<?> glClass,
                HostDiagRing diag) {
            if (gl11 == null || gl13 == null || gl14 == null || gl20 == null || gl30 == null) {
                return null;
            }
            MethodHandles.Lookup pub = MethodHandles.publicLookup();
            HudCapProbe capProbe = HudCapProbe.create(pub, glClass, diag);
            if (capProbe == null) {
                logInfo(diag, "HUD_LWJGL3_NO_CAPS", "LWJGL 3 capability provider unavailable");
                return null;
            }
            Object caps = capProbe.tryGetCapabilities();
            if (caps != null && !capProbe.openGl32(caps)) {
                logInfo(diag, "HUD_LWJGL3_UNSUPPORTED_GL",
                        "Current OpenGL context lacks OpenGL 3.2 support required for GLSL 1.50 core compositing");
                return null;
            }
            try {
                MethodType voidInt = MethodType.methodType(void.class, int.class);
                MethodType voidIntInt = MethodType.methodType(void.class, int.class, int.class);
                MethodType intVoid = MethodType.methodType(int.class);
                MethodType intInt = MethodType.methodType(int.class, int.class);
                MethodType intIntInt = MethodType.methodType(int.class, int.class, int.class);
                MethodType voidFourInts = MethodType.methodType(
                        void.class, int.class, int.class, int.class, int.class);

                MethodHandle genFbo = pub.findStatic(gl30, "glGenFramebuffers", intVoid);
                MethodHandle delFbo = pub.findStatic(gl30, "glDeleteFramebuffers", voidInt);
                MethodHandle bindFbo = pub.findStatic(gl30, "glBindFramebuffer", voidIntInt);
                MethodHandle genTex = pub.findStatic(gl11, "glGenTextures", intVoid);
                MethodHandle delTex = pub.findStatic(gl11, "glDeleteTextures", voidInt);
                MethodHandle bindTex = pub.findStatic(gl11, "glBindTexture", voidIntInt);
                MethodHandle texImg = pub.findStatic(
                        gl11,
                        "glTexImage2D",
                        MethodType.methodType(
                                void.class,
                                int.class, int.class, int.class, int.class,
                                int.class, int.class, int.class, int.class, ByteBuffer.class));
                MethodHandle texParami = pub.findStatic(
                        gl11, "glTexParameteri", MethodType.methodType(void.class, int.class, int.class, int.class));
                MethodHandle fbTex2D = pub.findStatic(
                        gl30,
                        "glFramebufferTexture2D",
                        MethodType.methodType(void.class, int.class, int.class, int.class, int.class, int.class));
                MethodHandle checkFb = pub.findStatic(gl30, "glCheckFramebufferStatus", intInt);
                MethodHandle getInt = pub.findStatic(gl11, "glGetInteger", intInt);
                MethodHandle getIntv = pub.findStatic(
                        gl11, "glGetIntegerv", MethodType.methodType(void.class, int.class, int[].class));
                MethodHandle getFltv = pub.findStatic(
                        gl11, "glGetFloatv", MethodType.methodType(void.class, int.class, float[].class));
                MethodHandle getBool = pub.findStatic(
                        gl11, "glGetBoolean", MethodType.methodType(boolean.class, int.class));
                MethodHandle getBoolv = pub.findStatic(
                        gl11, "glGetBooleanv", MethodType.methodType(void.class, int.class, ByteBuffer.class));
                MethodHandle viewport = pub.findStatic(gl11, "glViewport", voidFourInts);
                MethodHandle scissor = pub.findStatic(gl11, "glScissor", voidFourInts);
                MethodHandle clearCol = pub.findStatic(
                        gl11,
                        "glClearColor",
                        MethodType.methodType(void.class, float.class, float.class, float.class, float.class));
                MethodHandle clear = pub.findStatic(gl11, "glClear", voidInt);
                MethodHandle isEn = pub.findStatic(
                        gl11, "glIsEnabled", MethodType.methodType(boolean.class, int.class));
                MethodHandle en = pub.findStatic(gl11, "glEnable", voidInt);
                MethodHandle dis = pub.findStatic(gl11, "glDisable", voidInt);
                MethodHandle dMask = pub.findStatic(
                        gl11, "glDepthMask", MethodType.methodType(void.class, boolean.class));
                MethodHandle cMask = pub.findStatic(
                        gl11,
                        "glColorMask",
                        MethodType.methodType(
                                void.class, boolean.class, boolean.class, boolean.class, boolean.class));
                MethodHandle drawArrays = pub.findStatic(
                        gl11, "glDrawArrays", MethodType.methodType(void.class, int.class, int.class, int.class));
                MethodHandle activeTex = pub.findStatic(gl13, "glActiveTexture", voidInt);
                MethodHandle blendSep = pub.findStatic(gl14, "glBlendFuncSeparate", voidFourInts);

                MethodHandle createShader = pub.findStatic(gl20, "glCreateShader", intInt);
                MethodHandle shaderSrc = pub.findStatic(
                        gl20, "glShaderSource", MethodType.methodType(void.class, int.class, CharSequence.class));
                MethodHandle compileShader = pub.findStatic(gl20, "glCompileShader", voidInt);
                MethodHandle getShaderi = pub.findStatic(gl20, "glGetShaderi", intIntInt);
                MethodHandle getShaderLog = findStaticOptional(
                        pub, gl20, "glGetShaderInfoLog", MethodType.methodType(String.class, int.class));
                MethodHandle delShader = pub.findStatic(gl20, "glDeleteShader", voidInt);
                MethodHandle createProg = pub.findStatic(gl20, "glCreateProgram", intVoid);
                MethodHandle attachShader = pub.findStatic(gl20, "glAttachShader", voidIntInt);
                MethodHandle linkProg = pub.findStatic(gl20, "glLinkProgram", voidInt);
                MethodHandle getProgi = pub.findStatic(gl20, "glGetProgrami", intIntInt);
                MethodHandle getProgLog = findStaticOptional(
                        pub, gl20, "glGetProgramInfoLog", MethodType.methodType(String.class, int.class));
                MethodHandle delProg = pub.findStatic(gl20, "glDeleteProgram", voidInt);
                MethodHandle useProg = pub.findStatic(gl20, "glUseProgram", voidInt);
                MethodHandle getUniLoc = pub.findStatic(
                        gl20, "glGetUniformLocation", MethodType.methodType(int.class, int.class, CharSequence.class));
                MethodHandle uni1i = pub.findStatic(gl20, "glUniform1i", voidIntInt);
                MethodHandle genVao = pub.findStatic(gl30, "glGenVertexArrays", intVoid);
                MethodHandle delVao = pub.findStatic(gl30, "glDeleteVertexArrays", voidInt);
                MethodHandle bindVao = pub.findStatic(gl30, "glBindVertexArray", voidInt);
                MethodHandle bindSamplerCore = gl33 != null
                        ? findStaticOptional(pub, gl33, "glBindSampler", voidIntInt)
                        : null;
                MethodHandle bindSamplerArb = arbSampler != null
                        ? findStaticOptional(pub, arbSampler, "glBindSampler", voidIntInt)
                        : null;
                IndexedBlendHandles indexedBlend = IndexedBlendHandles.bind(
                        pub, gl30, "glGetIntegeri", extDrawBuffers2, gl40, arbDrawBuffersBlend,
                        capProbe, "LWJGL3", diag);

                return new Lwjgl3HudGl(
                        genFbo, delFbo, bindFbo,
                        genTex, delTex, bindTex, texImg, texParami,
                        fbTex2D, checkFb,
                        getInt, getIntv, getFltv, getBool, getBoolv,
                        viewport, scissor, clearCol, clear,
                        isEn, en, dis, dMask, cMask, drawArrays,
                        activeTex, blendSep,
                        createShader, shaderSrc, compileShader, getShaderi, getShaderLog, delShader,
                        createProg, attachShader, linkProg, getProgi, getProgLog, delProg,
                        useProg, getUniLoc, uni1i,
                        genVao, delVao, bindVao, bindSamplerCore, bindSamplerArb, indexedBlend, capProbe,
                        diag);
            } catch (NoSuchMethodException | IllegalAccessException | LinkageError e) {
                logInfo(diag, "HUD_LWJGL3_BIND_FAILED", "LWJGL 3 HUD method binding failed: " + e);
                return null;
            }
        }

        @Override
        public int genFramebuffer() {
            try {
                return (int) glGenFramebuffers.invokeExact();
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glGenFramebuffers", t);
            }
        }

        @Override
        public void deleteFramebuffer(int framebuffer) {
            try {
                glDeleteFramebuffers.invokeExact(framebuffer);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glDeleteFramebuffers", t);
            }
        }

        @Override
        public void bindFramebuffer(int target, int framebuffer) {
            try {
                glBindFramebuffer.invokeExact(target, framebuffer);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glBindFramebuffer", t);
            }
        }

        @Override
        public int genTexture() {
            try {
                return (int) glGenTextures.invokeExact();
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glGenTextures", t);
            }
        }

        @Override
        public void deleteTexture(int texture) {
            try {
                glDeleteTextures.invokeExact(texture);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glDeleteTextures", t);
            }
        }

        @Override
        public void bindTexture(int target, int texture) {
            try {
                glBindTexture.invokeExact(target, texture);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glBindTexture", t);
            }
        }

        @Override
        public void texImage2D(
                int target,
                int level,
                int internalFormat,
                int width,
                int height,
                int border,
                int format,
                int type,
                ByteBuffer data) {
            try {
                glTexImage2D.invokeExact(
                        target, level, internalFormat, width, height, border, format, type, data);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glTexImage2D", t);
            }
        }

        @Override
        public void texParameteri(int target, int pname, int param) {
            try {
                glTexParameteri.invokeExact(target, pname, param);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glTexParameteri", t);
            }
        }

        @Override
        public void framebufferTexture2D(
                int target, int attachment, int textarget, int texture, int level) {
            try {
                glFramebufferTexture2D.invokeExact(target, attachment, textarget, texture, level);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glFramebufferTexture2D", t);
            }
        }

        @Override
        public int checkFramebufferStatus(int target) {
            try {
                return (int) glCheckFramebufferStatus.invokeExact(target);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glCheckFramebufferStatus", t);
            }
        }

        @Override
        public int getInteger(int pname) {
            try {
                return (int) glGetInteger.invokeExact(pname);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glGetInteger", t);
            }
        }

        @Override
        public void getIntegerv(int pname, int[] out) {
            Objects.requireNonNull(out, "out");
            try {
                glGetIntegerv.invokeExact(pname, out);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glGetIntegerv", t);
            }
        }

        @Override
        public void getFloatv(int pname, float[] out) {
            Objects.requireNonNull(out, "out");
            try {
                glGetFloatv.invokeExact(pname, out);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glGetFloatv", t);
            }
        }

        @Override
        public void getBooleanv(int pname, boolean[] out) {
            Objects.requireNonNull(out, "out");
            readBooleans(glGetBooleanv, boolScratch, pname, out, diag, "LWJGL3.glGetBooleanv");
        }

        @Override
        public void viewport(int x, int y, int width, int height) {
            try {
                glViewport.invokeExact(x, y, width, height);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glViewport", t);
            }
        }

        @Override
        public void scissor(int x, int y, int width, int height) {
            try {
                glScissor.invokeExact(x, y, width, height);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glScissor", t);
            }
        }

        @Override
        public boolean isSupported() {
            return capProbe.openGl32(capProbe.tryGetCapabilities());
        }

        @Override
        public void clearColor(float r, float g, float b, float a) {
            try {
                glClearColor.invokeExact(r, g, b, a);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glClearColor", t);
            }
        }

        @Override
        public void clear(int mask) {
            try {
                glClear.invokeExact(mask);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glClear", t);
            }
        }

        @Override
        public boolean isEnabled(int cap) {
            try {
                return (boolean) glIsEnabled.invokeExact(cap);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glIsEnabled", t);
            }
        }

        @Override
        public void enable(int cap) {
            try {
                glEnable.invokeExact(cap);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glEnable", t);
            }
        }

        @Override
        public void disable(int cap) {
            try {
                glDisable.invokeExact(cap);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glDisable", t);
            }
        }

        @Override
        public void blendFuncSeparate(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
            try {
                glBlendFuncSeparate.invokeExact(srcRgb, dstRgb, srcAlpha, dstAlpha);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glBlendFuncSeparate", t);
            }
        }

        @Override
        public boolean supportsIndexedEnable() {
            return indexedBlend != null && indexedBlend.supportsEnable();
        }

        @Override
        public boolean isEnabledi(int cap, int index) {
            if (indexedBlend == null) {
                return HudGl.super.isEnabledi(cap, index);
            }
            return indexedBlend.isEnabledi(cap, index);
        }

        @Override
        public void enablei(int cap, int index) {
            if (indexedBlend == null) {
                HudGl.super.enablei(cap, index);
                return;
            }
            indexedBlend.enablei(cap, index);
        }

        @Override
        public void disablei(int cap, int index) {
            if (indexedBlend == null) {
                HudGl.super.disablei(cap, index);
                return;
            }
            indexedBlend.disablei(cap, index);
        }

        @Override
        public boolean supportsIndexedBlendFunc() {
            return indexedBlend != null && indexedBlend.supportsBlendFunc();
        }

        @Override
        public int getIntegeri(int pname, int index) {
            if (indexedBlend == null) {
                return HudGl.super.getIntegeri(pname, index);
            }
            return indexedBlend.getIntegeri(pname, index);
        }

        @Override
        public void blendFuncSeparatei(int buf, int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
            if (indexedBlend == null) {
                HudGl.super.blendFuncSeparatei(buf, srcRgb, dstRgb, srcAlpha, dstAlpha);
                return;
            }
            indexedBlend.blendFuncSeparatei(buf, srcRgb, dstRgb, srcAlpha, dstAlpha);
        }

        @Override
        public void activeTexture(int texture) {
            try {
                glActiveTexture.invokeExact(texture);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glActiveTexture", t);
            }
        }

        @Override
        public void blitOrCompositeQuad(int texture, int width, int height, int srcFactor, int dstFactor) {
            ensureCompositeResources();

            int prevProgram = getInteger(GL_CURRENT_PROGRAM);
            int prevVao = getInteger(GL_VERTEX_ARRAY_BINDING);
            compositeBlend.save(this, true);
            int prevActiveTex = getInteger(GL_ACTIVE_TEXTURE);
            activeTexture(GL_TEXTURE0);
            int prevTex2D = getInteger(GL_TEXTURE_BINDING_2D);
            MethodHandle samplerBind = resolveBindSampler();
            int prevSampler = samplerBind != null ? getInteger(GL_SAMPLER_BINDING) : 0;
            boolean prevDepth = isEnabled(GL_DEPTH_TEST);
            boolean prevCull = isEnabled(GL_CULL_FACE);
            boolean prevScissor = isEnabled(GL_SCISSOR_TEST);
            boolean prevDepthMask = getBoolean(GL_DEPTH_WRITEMASK);
            readBooleans(glGetBooleanv, boolScratch, GL_COLOR_WRITEMASK, colorMaskScratch, diag, "LWJGL3.glGetBooleanv");
            boolean cmR = colorMaskScratch[0];
            boolean cmG = colorMaskScratch[1];
            boolean cmB = colorMaskScratch[2];
            boolean cmA = colorMaskScratch[3];
            getIntegerv(GL_VIEWPORT, viewportScratch);
            int vpX = viewportScratch[0];
            int vpY = viewportScratch[1];
            int vpW = viewportScratch[2];
            int vpH = viewportScratch[3];

            Throwable primary = null;
            try {
                viewport(0, 0, width, height);
                disable(GL_DEPTH_TEST);
                disable(GL_CULL_FACE);
                disable(GL_SCISSOR_TEST);
                depthMask(false);
                colorMask(true, true, true, true);
                int alphaSrc = srcFactor == GL_SRC_ALPHA ? GL_ONE : srcFactor;
                compositeBlend.applyCompositeBlend(this, srcFactor, dstFactor, alphaSrc, dstFactor);
                if (samplerBind != null) {
                    bindSampler(samplerBind, 0, 0);
                }
                bindTexture(GL_TEXTURE_2D, texture);
                useProgram(compositeProgram);
                bindVertexArray(compositeVao);
                drawArrays(GL_TRIANGLES, 0, 3);
            } catch (Throwable t) {
                primary = t;
                throw rethrowUnchecked(t);
            } finally {
                Throwable restoreFailure = null;
                try {
                    bindVertexArray(prevVao);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(diag, "LWJGL3.composite.vao", primary, restoreFailure, t);
                }
                try {
                    useProgram(prevProgram);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(diag, "LWJGL3.composite.program", primary, restoreFailure, t);
                }
                try {
                    activeTexture(GL_TEXTURE0);
                    bindTexture(GL_TEXTURE_2D, prevTex2D);
                    if (samplerBind != null) {
                        bindSampler(samplerBind, 0, prevSampler);
                    }
                    activeTexture(prevActiveTex);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(diag, "LWJGL3.composite.tex", primary, restoreFailure, t);
                }
                restoreFailure = compositeBlend.restore(
                        this, diag, "LWJGL3.composite.blend", primary, restoreFailure);
                try {
                    setEnabled(this, GL_DEPTH_TEST, prevDepth);
                    setEnabled(this, GL_CULL_FACE, prevCull);
                    setEnabled(this, GL_SCISSOR_TEST, prevScissor);
                    depthMask(prevDepthMask);
                    colorMask(cmR, cmG, cmB, cmA);
                    viewport(vpX, vpY, vpW, vpH);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(diag, "LWJGL3.composite.state", primary, restoreFailure, t);
                }
                if (primary == null && restoreFailure != null) {
                    throw rethrowUnchecked(restoreFailure);
                }
            }
        }

        @Override
        public void releaseResources() {
            int prog = this.compositeProgram;
            int vao = this.compositeVao;
            this.compositeProgram = 0;
            this.compositeVao = 0;
            Throwable first = null;
            if (vao > 0) {
                try {
                    glDeleteVertexArrays.invokeExact(vao);
                } catch (Throwable t) {
                    first = recordRestoreFailure(diag, "LWJGL3.glDeleteVertexArrays", null, first, t);
                }
            }
            if (prog > 0) {
                try {
                    glDeleteProgram.invokeExact(prog);
                } catch (Throwable t) {
                    first = recordRestoreFailure(diag, "LWJGL3.glDeleteProgram", null, first, t);
                }
            }
            if (first != null) {
                throw rethrowUnchecked(first);
            }
        }

        private void ensureCompositeResources() {
            if (compositeProgram > 0 && compositeVao > 0) {
                return;
            }
            releaseResources();
            int vs = 0;
            int fs = 0;
            int prog = 0;
            int vao = 0;
            boolean ok = false;
            Throwable primary = null;
            try {
                vs = compileShader(GL_VERTEX_SHADER, FULLSCREEN_VERT_SRC);
                fs = compileShader(GL_FRAGMENT_SHADER, FULLSCREEN_FRAG_SRC);
                prog = (int) glCreateProgram.invokeExact();
                if (prog <= 0) {
                    throw new IllegalStateException("glCreateProgram returned 0");
                }
                glAttachShader.invokeExact(prog, vs);
                glAttachShader.invokeExact(prog, fs);
                glLinkProgram.invokeExact(prog);
                int linked = (int) glGetProgrami.invokeExact(prog, GL_LINK_STATUS);
                if (linked == GL_FALSE) {
                    String log = readInfoLog(glGetProgramInfoLog, prog);
                    logWarn(diag, "HUD_PROGRAM_LINK_FAIL", "HUD composite program link failed: " + log);
                    throw new IllegalStateException("HUD composite program link failed: " + log);
                }
                int loc = (int) glGetUniformLocation.invokeExact(prog, (CharSequence) "uHudTex");
                if (loc >= 0) {
                    int prevProg = getInteger(GL_CURRENT_PROGRAM);
                    try {
                        useProgram(prog);
                        glUniform1i.invokeExact(loc, 0);
                    } finally {
                        useProgram(prevProg);
                    }
                }
                vao = (int) glGenVertexArrays.invokeExact();
                if (vao <= 0) {
                    throw new IllegalStateException("glGenVertexArrays returned 0");
                }
                this.compositeProgram = prog;
                this.compositeVao = vao;
                ok = true;
            } catch (Throwable t) {
                primary = t;
                RuntimeException wrapped = wrapGlFailure(diag, "LWJGL3.ensureCompositeResources", t);
                primary = wrapped;
                throw wrapped;
            } finally {
                deleteShaderQuietly(vs);
                deleteShaderQuietly(fs);
                if (!ok) {
                    if (vao > 0) {
                        try {
                            glDeleteVertexArrays.invokeExact(vao);
                        } catch (Throwable t) {
                            recordRestoreFailure(diag, "LWJGL3.glDeleteVertexArrays", primary, null, t);
                        }
                    }
                    if (prog > 0) {
                        try {
                            glDeleteProgram.invokeExact(prog);
                        } catch (Throwable t) {
                            recordRestoreFailure(diag, "LWJGL3.glDeleteProgram", primary, null, t);
                        }
                    }
                }
            }
        }

        private int compileShader(int type, String src) throws Throwable {
            int shader = (int) glCreateShader.invokeExact(type);
            if (shader <= 0) {
                throw new IllegalStateException("glCreateShader returned 0 for type 0x" + Integer.toHexString(type));
            }
            boolean ok = false;
            try {
                glShaderSource.invokeExact(shader, (CharSequence) src);
                glCompileShader.invokeExact(shader);
                int compiled = (int) glGetShaderi.invokeExact(shader, GL_COMPILE_STATUS);
                if (compiled == GL_FALSE) {
                    String log = readInfoLog(glGetShaderInfoLog, shader);
                    logWarn(diag, "HUD_SHADER_COMPILE_FAIL", "HUD shader compile failed: " + log);
                    throw new IllegalStateException("HUD shader compile failed: " + log);
                }
                ok = true;
                return shader;
            } finally {
                if (!ok) {
                    deleteShaderQuietly(shader);
                }
            }
        }

        private void deleteShaderQuietly(int shader) {
            if (shader <= 0) {
                return;
            }
            try {
                glDeleteShader.invokeExact(shader);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                logWarn(diag, "HUD_CLEANUP_FAIL", "glDeleteShader failed: " + t);
            }
        }

        private String readInfoLog(MethodHandle handle, int id) {
            if (handle == null) {
                return "";
            }
            try {
                String log = (String) handle.invokeExact(id);
                return log != null ? log : "";
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                logWarn(diag, "HUD_INFO_LOG_FAIL", "Reading GL info log failed: " + t);
                return "";
            }
        }

        private boolean getBoolean(int pname) {
            try {
                return (boolean) glGetBoolean.invokeExact(pname);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glGetBoolean", t);
            }
        }

        private void depthMask(boolean flag) {
            try {
                glDepthMask.invokeExact(flag);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glDepthMask", t);
            }
        }

        @Override
        public void colorMask(boolean r, boolean g, boolean b, boolean a) {
            try {
                glColorMask.invokeExact(r, g, b, a);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glColorMask", t);
            }
        }

        private void useProgram(int program) {
            try {
                glUseProgram.invokeExact(program);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glUseProgram", t);
            }
        }

        private void bindVertexArray(int vao) {
            try {
                glBindVertexArray.invokeExact(vao);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glBindVertexArray", t);
            }
        }

        private void drawArrays(int mode, int first, int count) {
            try {
                glDrawArrays.invokeExact(mode, first, count);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glDrawArrays", t);
            }
        }

        private MethodHandle resolveBindSampler() {
            if (glBindSamplerCore == null && glBindSamplerArb == null) {
                return null;
            }
            Object caps = capProbe.tryGetCapabilities();
            if (caps == null) {
                return null;
            }
            if (glBindSamplerCore != null && capProbe.openGl33(caps)) {
                return glBindSamplerCore;
            }
            if (glBindSamplerArb != null && capProbe.arbSampler(caps)) {
                return glBindSamplerArb;
            }
            return null;
        }

        private void bindSampler(MethodHandle handle, int unit, int sampler) {
            try {
                handle.invokeExact(unit, sampler);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL3.glBindSampler", t);
            }
        }
    }

    /**
     * Reflective LWJGL 2 implementation of {@link HudGl} (Minecraft 1.7.10)
     * resolved once via {@link MethodHandle}, supporting both {@code GL30} and
     * {@code EXTFramebufferObject}. Uses reusable direct scratch buffers for
     * zero-allocation steady-state queries and a fixed-function textured quad
     * for compositing.
     */
    public static final class Lwjgl2HudGl implements HudGl {
        private static final int SCRATCH_LANES = 16;

        private final FboOps coreFbo;
        private final FboOps arbFbo;
        private final FboOps extFbo;
        private final IndexedBlendHandles indexedBlend;
        private final HudCapProbe capProbe;
        private final MethodHandle glGenTextures;
        private final MethodHandle glDeleteTextures;
        private final MethodHandle glBindTexture;
        private final MethodHandle glTexImage2D;
        private final MethodHandle glTexParameteri;
        private final MethodHandle glGetInteger;
        private final MethodHandle glGetIntegerBuf;
        private final MethodHandle glGetFloatBuf;
        private final MethodHandle glGetBoolean;
        private final MethodHandle glGetBooleanBuf;
        private final MethodHandle glViewport;
        private final MethodHandle glScissor;
        private final MethodHandle glClearColor;
        private final MethodHandle glClear;
        private final MethodHandle glIsEnabled;
        private final MethodHandle glEnable;
        private final MethodHandle glDisable;
        private final MethodHandle glDepthMask;
        private final MethodHandle glColorMask;
        private final MethodHandle glBlendFunc;
        private final MethodHandle glBlendFuncSeparate;
        private final MethodHandle glActiveTexture;
        private final MethodHandle glUseProgram;
        private final MethodHandle glMatrixMode;
        private final MethodHandle glPushMatrix;
        private final MethodHandle glPopMatrix;
        private final MethodHandle glLoadIdentity;
        private final MethodHandle glColor4f;
        private final MethodHandle glBegin;
        private final MethodHandle glEnd;
        private final MethodHandle glTexCoord2f;
        private final MethodHandle glVertex2f;
        private final IntBuffer intScratch;
        private final FloatBuffer floatScratch;
        private final ByteBuffer boolScratch;
        private final int[] viewportScratch;
        private final boolean[] colorMaskScratch;
        private final float[] currentColorScratch;
        private final SavedBlendState compositeBlend;
        private final HostDiagRing diag;

        private Lwjgl2HudGl(
                FboOps coreFbo,
                FboOps arbFbo,
                FboOps extFbo,
                IndexedBlendHandles indexedBlend,
                HudCapProbe capProbe,
                MethodHandle glGenTextures,
                MethodHandle glDeleteTextures,
                MethodHandle glBindTexture,
                MethodHandle glTexImage2D,
                MethodHandle glTexParameteri,
                MethodHandle glGetInteger,
                MethodHandle glGetIntegerBuf,
                MethodHandle glGetFloatBuf,
                MethodHandle glGetBoolean,
                MethodHandle glGetBooleanBuf,
                MethodHandle glViewport,
                MethodHandle glScissor,
                MethodHandle glClearColor,
                MethodHandle glClear,
                MethodHandle glIsEnabled,
                MethodHandle glEnable,
                MethodHandle glDisable,
                MethodHandle glDepthMask,
                MethodHandle glColorMask,
                MethodHandle glBlendFunc,
                MethodHandle glBlendFuncSeparate,
                MethodHandle glActiveTexture,
                MethodHandle glUseProgram,
                MethodHandle glMatrixMode,
                MethodHandle glPushMatrix,
                MethodHandle glPopMatrix,
                MethodHandle glLoadIdentity,
                MethodHandle glColor4f,
                MethodHandle glBegin,
                MethodHandle glEnd,
                MethodHandle glTexCoord2f,
                MethodHandle glVertex2f,
                HostDiagRing diag) {
            this.coreFbo = coreFbo;
            this.arbFbo = arbFbo;
            this.extFbo = extFbo;
            this.indexedBlend = indexedBlend;
            this.capProbe = capProbe;
            this.glGenTextures = glGenTextures;
            this.glDeleteTextures = glDeleteTextures;
            this.glBindTexture = glBindTexture;
            this.glTexImage2D = glTexImage2D;
            this.glTexParameteri = glTexParameteri;
            this.glGetInteger = glGetInteger;
            this.glGetIntegerBuf = glGetIntegerBuf;
            this.glGetFloatBuf = glGetFloatBuf;
            this.glGetBoolean = glGetBoolean;
            this.glGetBooleanBuf = glGetBooleanBuf;
            this.glViewport = glViewport;
            this.glScissor = glScissor;
            this.glClearColor = glClearColor;
            this.glClear = glClear;
            this.glIsEnabled = glIsEnabled;
            this.glEnable = glEnable;
            this.glDisable = glDisable;
            this.glDepthMask = glDepthMask;
            this.glColorMask = glColorMask;
            this.glBlendFunc = glBlendFunc;
            this.glBlendFuncSeparate = glBlendFuncSeparate;
            this.glActiveTexture = glActiveTexture;
            this.glUseProgram = glUseProgram;
            this.glMatrixMode = glMatrixMode;
            this.glPushMatrix = glPushMatrix;
            this.glPopMatrix = glPopMatrix;
            this.glLoadIdentity = glLoadIdentity;
            this.glColor4f = glColor4f;
            this.glBegin = glBegin;
            this.glEnd = glEnd;
            this.glTexCoord2f = glTexCoord2f;
            this.glVertex2f = glVertex2f;
            this.intScratch = ByteBuffer.allocateDirect(SCRATCH_LANES * 4)
                    .order(ByteOrder.nativeOrder())
                    .asIntBuffer();
            this.floatScratch = ByteBuffer.allocateDirect(SCRATCH_LANES * 4)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer();
            this.boolScratch = ByteBuffer.allocateDirect(SCRATCH_LANES).order(ByteOrder.nativeOrder());
            this.viewportScratch = new int[4];
            this.colorMaskScratch = new boolean[4];
            this.currentColorScratch = new float[4];
            this.compositeBlend = new SavedBlendState();
            this.diag = diag;
        }

        /** Binds LWJGL 2 entry points from {@code loader}, or returns {@code null} if unavailable. */
        public static Lwjgl2HudGl bind(ClassLoader loader) {
            return bind(loader, null);
        }

        /** Binds LWJGL 2 entry points from {@code loader}, logging failure when {@code diag != null}. */
        public static Lwjgl2HudGl bind(ClassLoader loader, HostDiagRing diag) {
            ClassLoader cl = loader != null ? loader : VesselHudCacheBridge.class.getClassLoader();
            try {
                Class<?> gl11 = Class.forName("org.lwjgl.opengl.GL11", false, cl);
                Class<?> gl13 = Class.forName("org.lwjgl.opengl.GL13", false, cl);
                Class<?> gl14 = loadClassOptional("org.lwjgl.opengl.GL14", cl);
                Class<?> gl20 = loadClassOptional("org.lwjgl.opengl.GL20", cl);
                Class<?> gl30 = loadClassOptional("org.lwjgl.opengl.GL30", cl);
                Class<?> arbFbo = loadClassOptional("org.lwjgl.opengl.ARBFramebufferObject", cl);
                Class<?> extFbo = loadClassOptional("org.lwjgl.opengl.EXTFramebufferObject", cl);
                Class<?> gl40 = loadClassOptional("org.lwjgl.opengl.GL40", cl);
                Class<?> arbDrawBuffersBlend = loadClassOptional("org.lwjgl.opengl.ARBDrawBuffersBlend", cl);
                Class<?> extDrawBuffers2 = loadClassOptional("org.lwjgl.opengl.EXTDrawBuffers2", cl);
                Class<?> glCtx = loadClassOptional("org.lwjgl.opengl.GLContext", cl);
                return bindFromClasses(
                        gl11, gl13, gl14, gl20, gl30, arbFbo, extFbo,
                        gl40, arbDrawBuffersBlend, extDrawBuffers2, glCtx, diag);
            } catch (ClassNotFoundException | LinkageError e) {
                logInfo(diag, "HUD_LWJGL2_UNAVAILABLE", "LWJGL 2 OpenGL classes unavailable: " + e);
                return null;
            }
        }

        static Lwjgl2HudGl bindFromClasses(
                Class<?> gl11,
                Class<?> gl13,
                Class<?> gl14,
                Class<?> gl20,
                Class<?> gl30,
                Class<?> arbFboClass,
                Class<?> extFboClass,
                Class<?> glCtxClass,
                HostDiagRing diag) {
            return bindFromClasses(
                    gl11, gl13, gl14, gl20, gl30, arbFboClass, extFboClass, null, null, null, glCtxClass, diag);
        }

        static Lwjgl2HudGl bindFromClasses(
                Class<?> gl11,
                Class<?> gl13,
                Class<?> gl14,
                Class<?> gl20,
                Class<?> gl30,
                Class<?> arbFboClass,
                Class<?> extFboClass,
                Class<?> gl40,
                Class<?> arbDrawBuffersBlend,
                Class<?> extDrawBuffers2,
                Class<?> glCtxClass,
                HostDiagRing diag) {
            if (gl11 == null || gl13 == null) {
                return null;
            }
            MethodHandles.Lookup pub = MethodHandles.publicLookup();
            HudCapProbe capProbe = HudCapProbe.create(pub, glCtxClass, diag);
            if (capProbe == null) {
                logInfo(diag, "HUD_LWJGL2_NO_CAPS", "LWJGL 2 capability provider unavailable");
                return null;
            }
            MethodType voidVoid = MethodType.methodType(void.class);
            MethodType voidInt = MethodType.methodType(void.class, int.class);
            MethodType voidIntInt = MethodType.methodType(void.class, int.class, int.class);
            MethodType voidFloatFloat = MethodType.methodType(void.class, float.class, float.class);
            MethodType voidFourFloats = MethodType.methodType(
                    void.class, float.class, float.class, float.class, float.class);
            MethodType voidFourInts = MethodType.methodType(
                    void.class, int.class, int.class, int.class, int.class);
            MethodType intVoid = MethodType.methodType(int.class);
            MethodType intInt = MethodType.methodType(int.class, int.class);

            FboOps coreFbo = FboOps.bind(pub, gl30, "");
            FboOps arbFbo = FboOps.bind(pub, arbFboClass, "");
            FboOps extFbo = FboOps.bind(pub, extFboClass, "EXT");
            if (coreFbo == null && arbFbo == null && extFbo == null) {
                logInfo(diag, "HUD_LWJGL2_NO_FBO", "LWJGL 2 FBO entry points not found");
                return null;
            }
            Object caps = capProbe.tryGetCapabilities();
            if (caps != null && selectFboOps(capProbe, caps, coreFbo, arbFbo, extFbo) == null) {
                logInfo(diag, "HUD_LWJGL2_UNSUPPORTED_FBO",
                        "Current OpenGL context lacks supported split read/draw framebuffer operations");
                return null;
            }
            try {
                MethodHandle genTex = pub.findStatic(gl11, "glGenTextures", intVoid);
                MethodHandle delTex = pub.findStatic(gl11, "glDeleteTextures", voidInt);
                MethodHandle bindTex = pub.findStatic(gl11, "glBindTexture", voidIntInt);
                MethodHandle texImg = pub.findStatic(
                        gl11,
                        "glTexImage2D",
                        MethodType.methodType(
                                void.class,
                                int.class, int.class, int.class, int.class,
                                int.class, int.class, int.class, int.class, ByteBuffer.class));
                MethodHandle texParami = pub.findStatic(
                        gl11, "glTexParameteri", MethodType.methodType(void.class, int.class, int.class, int.class));
                MethodHandle getInt = pub.findStatic(gl11, "glGetInteger", intInt);
                MethodHandle getIntBuf = pub.findStatic(
                        gl11, "glGetInteger", MethodType.methodType(void.class, int.class, IntBuffer.class));
                MethodHandle getFltBuf = pub.findStatic(
                        gl11, "glGetFloat", MethodType.methodType(void.class, int.class, FloatBuffer.class));
                MethodHandle getBool = pub.findStatic(
                        gl11, "glGetBoolean", MethodType.methodType(boolean.class, int.class));
                MethodHandle getBoolBuf = pub.findStatic(
                        gl11, "glGetBoolean", MethodType.methodType(void.class, int.class, ByteBuffer.class));
                MethodHandle viewport = pub.findStatic(gl11, "glViewport", voidFourInts);
                MethodHandle scissor = pub.findStatic(gl11, "glScissor", voidFourInts);
                MethodHandle clearCol = pub.findStatic(gl11, "glClearColor", voidFourFloats);
                MethodHandle clear = pub.findStatic(gl11, "glClear", voidInt);
                MethodHandle isEn = pub.findStatic(
                        gl11, "glIsEnabled", MethodType.methodType(boolean.class, int.class));
                MethodHandle en = pub.findStatic(gl11, "glEnable", voidInt);
                MethodHandle dis = pub.findStatic(gl11, "glDisable", voidInt);
                MethodHandle dMask = pub.findStatic(
                        gl11, "glDepthMask", MethodType.methodType(void.class, boolean.class));
                MethodHandle cMask = pub.findStatic(
                        gl11,
                        "glColorMask",
                        MethodType.methodType(
                                void.class, boolean.class, boolean.class, boolean.class, boolean.class));
                MethodHandle blendFunc = pub.findStatic(gl11, "glBlendFunc", voidIntInt);
                MethodHandle blendSep = gl14 != null
                        ? findStaticOptional(pub, gl14, "glBlendFuncSeparate", voidFourInts)
                        : null;
                MethodHandle activeTex = pub.findStatic(gl13, "glActiveTexture", voidInt);
                MethodHandle useProg = gl20 != null
                        ? findStaticOptional(pub, gl20, "glUseProgram", voidInt)
                        : null;
                MethodHandle matrixMode = pub.findStatic(gl11, "glMatrixMode", voidInt);
                MethodHandle pushMatrix = pub.findStatic(gl11, "glPushMatrix", voidVoid);
                MethodHandle popMatrix = pub.findStatic(gl11, "glPopMatrix", voidVoid);
                MethodHandle loadIdentity = pub.findStatic(gl11, "glLoadIdentity", voidVoid);
                MethodHandle color4f = pub.findStatic(gl11, "glColor4f", voidFourFloats);
                MethodHandle begin = pub.findStatic(gl11, "glBegin", voidInt);
                MethodHandle end = pub.findStatic(gl11, "glEnd", voidVoid);
                MethodHandle texCoord2f = pub.findStatic(gl11, "glTexCoord2f", voidFloatFloat);
                MethodHandle vertex2f = pub.findStatic(gl11, "glVertex2f", voidFloatFloat);

                IndexedBlendHandles indexedBlend = IndexedBlendHandles.bind(
                        pub, gl30, "glGetInteger", extDrawBuffers2, gl40, arbDrawBuffersBlend,
                        capProbe, "LWJGL2", diag);

                return new Lwjgl2HudGl(
                        coreFbo, arbFbo, extFbo, indexedBlend, capProbe,
                        genTex, delTex, bindTex, texImg, texParami,
                        getInt, getIntBuf, getFltBuf, getBool, getBoolBuf,
                        viewport, scissor, clearCol, clear,
                        isEn, en, dis, dMask, cMask, blendFunc, blendSep,
                        activeTex, useProg,
                        matrixMode, pushMatrix, popMatrix, loadIdentity,
                        color4f, begin, end, texCoord2f, vertex2f,
                        diag);
            } catch (NoSuchMethodException | IllegalAccessException | LinkageError e) {
                logInfo(diag, "HUD_LWJGL2_BIND_FAILED", "LWJGL 2 HUD method binding failed: " + e);
                return null;
            }
        }

        private static FboOps selectFboOps(
                HudCapProbe capProbe, Object caps, FboOps coreFbo, FboOps arbFbo, FboOps extFbo) {
            if (caps == null) {
                return null;
            }
            if (coreFbo != null && capProbe.openGl30(caps)) {
                return coreFbo;
            }
            if (arbFbo != null && capProbe.arbFbo(caps)) {
                return arbFbo;
            }
            if (extFbo != null && capProbe.extFbo(caps) && capProbe.extFboBlit(caps)) {
                return extFbo;
            }
            return null;
        }

        private FboOps requireFboOps() {
            FboOps ops = selectFboOps(capProbe, capProbe.tryGetCapabilities(), coreFbo, arbFbo, extFbo);
            if (ops == null) {
                throw new IllegalStateException(
                        "Current OpenGL context lacks supported split read/draw framebuffer operations");
            }
            return ops;
        }

        @Override
        public boolean isSupported() {
            return selectFboOps(capProbe, capProbe.tryGetCapabilities(), coreFbo, arbFbo, extFbo) != null;
        }

        @Override
        public int genFramebuffer() {
            try {
                return (int) requireFboOps().gen.invokeExact();
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glGenFramebuffers", t);
            }
        }

        @Override
        public void deleteFramebuffer(int framebuffer) {
            try {
                requireFboOps().delete.invokeExact(framebuffer);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glDeleteFramebuffers", t);
            }
        }

        @Override
        public void bindFramebuffer(int target, int framebuffer) {
            try {
                requireFboOps().bind.invokeExact(target, framebuffer);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glBindFramebuffer", t);
            }
        }

        @Override
        public int genTexture() {
            try {
                return (int) glGenTextures.invokeExact();
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glGenTextures", t);
            }
        }

        @Override
        public void deleteTexture(int texture) {
            try {
                glDeleteTextures.invokeExact(texture);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glDeleteTextures", t);
            }
        }

        @Override
        public void bindTexture(int target, int texture) {
            try {
                glBindTexture.invokeExact(target, texture);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glBindTexture", t);
            }
        }

        @Override
        public void texImage2D(
                int target,
                int level,
                int internalFormat,
                int width,
                int height,
                int border,
                int format,
                int type,
                ByteBuffer data) {
            try {
                glTexImage2D.invokeExact(
                        target, level, internalFormat, width, height, border, format, type, data);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glTexImage2D", t);
            }
        }

        @Override
        public void texParameteri(int target, int pname, int param) {
            try {
                glTexParameteri.invokeExact(target, pname, param);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glTexParameteri", t);
            }
        }

        @Override
        public void framebufferTexture2D(
                int target, int attachment, int textarget, int texture, int level) {
            try {
                requireFboOps().framebufferTexture2D.invokeExact(target, attachment, textarget, texture, level);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glFramebufferTexture2D", t);
            }
        }

        @Override
        public int checkFramebufferStatus(int target) {
            try {
                return (int) requireFboOps().checkStatus.invokeExact(target);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glCheckFramebufferStatus", t);
            }
        }

        @Override
        public int getInteger(int pname) {
            try {
                return (int) glGetInteger.invokeExact(pname);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glGetInteger", t);
            }
        }

        @Override
        public void getIntegerv(int pname, int[] out) {
            Objects.requireNonNull(out, "out");
            if (out.length == 0) {
                return;
            }
            int count = Math.min(out.length, intScratch.capacity());
            intScratch.clear();
            for (int i = 0; i < count; i++) {
                intScratch.put(i, 0);
            }
            try {
                glGetIntegerBuf.invokeExact(pname, intScratch);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glGetInteger(IntBuffer)", t);
            }
            for (int i = 0; i < count; i++) {
                out[i] = intScratch.get(i);
            }
        }

        @Override
        public void getFloatv(int pname, float[] out) {
            Objects.requireNonNull(out, "out");
            if (out.length == 0) {
                return;
            }
            int count = Math.min(out.length, floatScratch.capacity());
            floatScratch.clear();
            for (int i = 0; i < count; i++) {
                floatScratch.put(i, 0.0f);
            }
            try {
                glGetFloatBuf.invokeExact(pname, floatScratch);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glGetFloat(FloatBuffer)", t);
            }
            for (int i = 0; i < count; i++) {
                out[i] = floatScratch.get(i);
            }
        }

        @Override
        public void getBooleanv(int pname, boolean[] out) {
            Objects.requireNonNull(out, "out");
            readBooleans(glGetBooleanBuf, boolScratch, pname, out, diag, "LWJGL2.glGetBoolean");
        }

        @Override
        public void viewport(int x, int y, int width, int height) {
            try {
                glViewport.invokeExact(x, y, width, height);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glViewport", t);
            }
        }

        @Override
        public void scissor(int x, int y, int width, int height) {
            try {
                glScissor.invokeExact(x, y, width, height);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glScissor", t);
            }
        }

        @Override
        public void clearColor(float r, float g, float b, float a) {
            try {
                glClearColor.invokeExact(r, g, b, a);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glClearColor", t);
            }
        }

        @Override
        public void clear(int mask) {
            try {
                glClear.invokeExact(mask);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glClear", t);
            }
        }

        @Override
        public boolean isEnabled(int cap) {
            try {
                return (boolean) glIsEnabled.invokeExact(cap);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glIsEnabled", t);
            }
        }

        @Override
        public void enable(int cap) {
            try {
                glEnable.invokeExact(cap);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glEnable", t);
            }
        }

        @Override
        public void disable(int cap) {
            try {
                glDisable.invokeExact(cap);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glDisable", t);
            }
        }

        @Override
        public void blendFuncSeparate(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
            try {
                if (glBlendFuncSeparate != null && capProbe.openGl14(capProbe.tryGetCapabilities())) {
                    glBlendFuncSeparate.invokeExact(srcRgb, dstRgb, srcAlpha, dstAlpha);
                } else {
                    glBlendFunc.invokeExact(srcRgb, dstRgb);
                }
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glBlendFuncSeparate", t);
            }
        }

        @Override
        public boolean supportsIndexedEnable() {
            return indexedBlend != null && indexedBlend.supportsEnable();
        }

        @Override
        public boolean isEnabledi(int cap, int index) {
            if (indexedBlend == null) {
                return HudGl.super.isEnabledi(cap, index);
            }
            return indexedBlend.isEnabledi(cap, index);
        }

        @Override
        public void enablei(int cap, int index) {
            if (indexedBlend == null) {
                HudGl.super.enablei(cap, index);
                return;
            }
            indexedBlend.enablei(cap, index);
        }

        @Override
        public void disablei(int cap, int index) {
            if (indexedBlend == null) {
                HudGl.super.disablei(cap, index);
                return;
            }
            indexedBlend.disablei(cap, index);
        }

        @Override
        public boolean supportsIndexedBlendFunc() {
            return indexedBlend != null && indexedBlend.supportsBlendFunc();
        }

        @Override
        public int getIntegeri(int pname, int index) {
            if (indexedBlend == null) {
                return HudGl.super.getIntegeri(pname, index);
            }
            return indexedBlend.getIntegeri(pname, index);
        }

        @Override
        public void blendFuncSeparatei(int buf, int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
            if (indexedBlend == null) {
                HudGl.super.blendFuncSeparatei(buf, srcRgb, dstRgb, srcAlpha, dstAlpha);
                return;
            }
            indexedBlend.blendFuncSeparatei(buf, srcRgb, dstRgb, srcAlpha, dstAlpha);
        }

        @Override
        public void activeTexture(int texture) {
            try {
                glActiveTexture.invokeExact(texture);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glActiveTexture", t);
            }
        }

        @Override
        public void blitOrCompositeQuad(int texture, int width, int height, int srcFactor, int dstFactor) {
            Object caps = capProbe.tryGetCapabilities();
            boolean hasProgram = glUseProgram != null && capProbe.openGl20(caps);
            boolean hasBlendSep = glBlendFuncSeparate != null && capProbe.openGl14(caps);
            int prevProgram = hasProgram ? getInteger(GL_CURRENT_PROGRAM) : 0;
            compositeBlend.save(this, hasBlendSep);
            int prevActiveTex = getInteger(GL_ACTIVE_TEXTURE);
            activeTexture(GL_TEXTURE0);
            int prevTex2D = getInteger(GL_TEXTURE_BINDING_2D);
            boolean prevTex2DEnabled = isEnabled(GL_TEXTURE_2D);
            boolean prevDepth = isEnabled(GL_DEPTH_TEST);
            boolean prevCull = isEnabled(GL_CULL_FACE);
            boolean prevScissor = isEnabled(GL_SCISSOR_TEST);
            boolean prevLighting = isEnabled(GL_LIGHTING);
            boolean prevAlphaTest = isEnabled(GL_ALPHA_TEST);
            boolean prevDepthMask = getBoolean(GL_DEPTH_WRITEMASK);
            readBooleans(glGetBooleanBuf, boolScratch, GL_COLOR_WRITEMASK, colorMaskScratch, diag, "LWJGL2.glGetBoolean");
            boolean cmR = colorMaskScratch[0];
            boolean cmG = colorMaskScratch[1];
            boolean cmB = colorMaskScratch[2];
            boolean cmA = colorMaskScratch[3];
            int prevMatrixMode = getInteger(GL_MATRIX_MODE);
            getIntegerv(GL_VIEWPORT, viewportScratch);
            int vpX = viewportScratch[0];
            int vpY = viewportScratch[1];
            int vpW = viewportScratch[2];
            int vpH = viewportScratch[3];
            getFloatv(GL_CURRENT_COLOR, currentColorScratch);
            float colR = currentColorScratch[0];
            float colG = currentColorScratch[1];
            float colB = currentColorScratch[2];
            float colA = currentColorScratch[3];

            boolean pushedProj = false;
            boolean pushedMv = false;
            Throwable primary = null;
            try {
                if (hasProgram) {
                    useProgram(0);
                }
                viewport(0, 0, width, height);
                disable(GL_DEPTH_TEST);
                disable(GL_CULL_FACE);
                disable(GL_SCISSOR_TEST);
                disable(GL_LIGHTING);
                disable(GL_ALPHA_TEST);
                depthMask(false);
                colorMask(true, true, true, true);
                enable(GL_TEXTURE_2D);
                bindTexture(GL_TEXTURE_2D, texture);
                int alphaSrc = srcFactor == GL_SRC_ALPHA ? GL_ONE : srcFactor;
                compositeBlend.applyCompositeBlend(this, srcFactor, dstFactor, alphaSrc, dstFactor);

                matrixMode(GL_PROJECTION);
                pushMatrix();
                pushedProj = true;
                loadIdentity();

                matrixMode(GL_MODELVIEW);
                pushMatrix();
                pushedMv = true;
                loadIdentity();

                glColor4f.invokeExact(1.0f, 1.0f, 1.0f, 1.0f);
                glBegin.invokeExact(GL_QUADS);
                Throwable drawFailure = null;
                try {
                    glTexCoord2f.invokeExact(0.0f, 0.0f);
                    glVertex2f.invokeExact(-1.0f, -1.0f);
                    glTexCoord2f.invokeExact(1.0f, 0.0f);
                    glVertex2f.invokeExact(1.0f, -1.0f);
                    glTexCoord2f.invokeExact(1.0f, 1.0f);
                    glVertex2f.invokeExact(1.0f, 1.0f);
                    glTexCoord2f.invokeExact(0.0f, 1.0f);
                    glVertex2f.invokeExact(-1.0f, 1.0f);
                } catch (Throwable t) {
                    drawFailure = t;
                    throw t;
                } finally {
                    try {
                        glEnd.invokeExact();
                    } catch (Throwable endErr) {
                        if (drawFailure != null) {
                            recordRestoreFailure(diag, "LWJGL2.composite.glEnd", drawFailure, null, endErr);
                        } else {
                            throw endErr;
                        }
                    }
                }
            } catch (Throwable t) {
                primary = t;
                RuntimeException wrapped = wrapGlFailure(diag, "LWJGL2.blitOrCompositeQuad", t);
                primary = wrapped;
                throw wrapped;
            } finally {
                Throwable restoreFailure = null;
                if (pushedMv) {
                    try {
                        matrixMode(GL_MODELVIEW);
                        popMatrix();
                    } catch (Throwable t) {
                        restoreFailure = recordRestoreFailure(diag, "LWJGL2.composite.popMv", primary, restoreFailure, t);
                    }
                }
                if (pushedProj) {
                    try {
                        matrixMode(GL_PROJECTION);
                        popMatrix();
                    } catch (Throwable t) {
                        restoreFailure = recordRestoreFailure(diag, "LWJGL2.composite.popProj", primary, restoreFailure, t);
                    }
                }
                try {
                    matrixMode(prevMatrixMode);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(diag, "LWJGL2.composite.matrixMode", primary, restoreFailure, t);
                }
                if (hasProgram) {
                    try {
                        useProgram(prevProgram);
                    } catch (Throwable t) {
                        restoreFailure = recordRestoreFailure(diag, "LWJGL2.composite.program", primary, restoreFailure, t);
                    }
                }
                try {
                    activeTexture(GL_TEXTURE0);
                    bindTexture(GL_TEXTURE_2D, prevTex2D);
                    setEnabled(this, GL_TEXTURE_2D, prevTex2DEnabled);
                    activeTexture(prevActiveTex);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(diag, "LWJGL2.composite.tex", primary, restoreFailure, t);
                }
                try {
                    glColor4f.invokeExact(colR, colG, colB, colA);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(diag, "LWJGL2.composite.color", primary, restoreFailure, t);
                }
                restoreFailure = compositeBlend.restore(
                        this, diag, "LWJGL2.composite.blend", primary, restoreFailure);
                try {
                    setEnabled(this, GL_DEPTH_TEST, prevDepth);
                    setEnabled(this, GL_CULL_FACE, prevCull);
                    setEnabled(this, GL_SCISSOR_TEST, prevScissor);
                    setEnabled(this, GL_LIGHTING, prevLighting);
                    setEnabled(this, GL_ALPHA_TEST, prevAlphaTest);
                    depthMask(prevDepthMask);
                    colorMask(cmR, cmG, cmB, cmA);
                    viewport(vpX, vpY, vpW, vpH);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(diag, "LWJGL2.composite.state", primary, restoreFailure, t);
                }
                if (primary == null && restoreFailure != null) {
                    throw rethrowUnchecked(restoreFailure);
                }
            }
        }

        private boolean getBoolean(int pname) {
            try {
                return (boolean) glGetBoolean.invokeExact(pname);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glGetBoolean", t);
            }
        }

        private void depthMask(boolean flag) {
            try {
                glDepthMask.invokeExact(flag);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glDepthMask", t);
            }
        }

        @Override
        public void colorMask(boolean r, boolean g, boolean b, boolean a) {
            try {
                glColorMask.invokeExact(r, g, b, a);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glColorMask", t);
            }
        }

        private void useProgram(int program) {
            try {
                glUseProgram.invokeExact(program);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glUseProgram", t);
            }
        }

        private void matrixMode(int mode) {
            try {
                glMatrixMode.invokeExact(mode);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glMatrixMode", t);
            }
        }

        private void pushMatrix() {
            try {
                glPushMatrix.invokeExact();
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glPushMatrix", t);
            }
        }

        private void popMatrix() {
            try {
                glPopMatrix.invokeExact();
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glPopMatrix", t);
            }
        }

        private void loadIdentity() {
            try {
                glLoadIdentity.invokeExact();
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "LWJGL2.glLoadIdentity", t);
            }
        }
    }

    // -----------------------------------------------------------------------
    // Bridge state
    // -----------------------------------------------------------------------

    private final HostDiagRing diag;
    private final HudTarget target;
    private final HudStateKey lastRenderedKey;
    private final int[] savedViewport;
    private final int[] savedScissorBox;
    private final float[] savedClearColor;
    private final boolean[] savedColorMask;
    private final SavedBlendState savedBlend;

    private volatile boolean enabled = true;
    private int maxFboDim;
    private int maxStaleFrames = DEFAULT_MAX_STALE_FRAMES;
    private int animatedMaxStaleFrames = DEFAULT_ANIMATED_MAX_STALE_FRAMES;
    private BlendMode blendMode = BlendMode.PREMULTIPLIED_ALPHA;

    private boolean hasCachedFrame;
    private boolean dirty = true;
    private boolean inExecute;
    private int framesSinceRedraw;

    private long hits;
    private long misses;
    private long bypasses;
    private long invalidations;
    private long skippedHidden;

    /** Creates an enabled HUD cache bridge with default limits ({@value #MAX_FBO_DIM}px max). */
    public VesselHudCacheBridge() {
        this(null, MAX_FBO_DIM);
    }

    /** Creates an enabled HUD cache bridge logging warnings to {@code diag} (may be {@code null}). */
    public VesselHudCacheBridge(HostDiagRing diag) {
        this(diag, MAX_FBO_DIM);
    }

    /** Creates an enabled HUD cache bridge with a custom maximum FBO dimension in {@code [1, 8192]}. */
    public VesselHudCacheBridge(HostDiagRing diag, int maxFboDim) {
        validateMaxFboDim(maxFboDim);
        this.diag = diag;
        this.maxFboDim = maxFboDim;
        this.target = new HudTarget();
        this.lastRenderedKey = new HudStateKey();
        this.savedViewport = new int[4];
        this.savedScissorBox = new int[4];
        this.savedClearColor = new float[4];
        this.savedColorMask = new boolean[4];
        this.savedBlend = new SavedBlendState();
    }

    // -----------------------------------------------------------------------
    // Configuration
    // -----------------------------------------------------------------------

    /** Returns {@code true} if HUD caching is enabled. */
    public boolean isEnabled() {
        return enabled;
    }

    /** Enables or disables HUD caching. Disabling forces direct rendering on subsequent frames. */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /** Returns the maximum permitted FBO dimension in pixels ({@code 1..8192}). */
    public int maxFboDim() {
        return maxFboDim;
    }

    /** Sets the maximum permitted FBO dimension in pixels ({@code 1..8192}). */
    public void setMaxFboDim(int maxFboDim) {
        validateMaxFboDim(maxFboDim);
        this.maxFboDim = maxFboDim;
    }

    /**
     * Returns the maximum number of consecutive cached frames served before forcing a
     * refresh when no animated sprite is present ({@code 0} = strictly event-driven).
     */
    public int maxStaleFrames() {
        return maxStaleFrames;
    }

    /**
     * Sets the maximum consecutive cached frames before forcing a refresh
     * ({@code 0} disables periodic refresh).
     */
    public void setMaxStaleFrames(int maxStaleFrames) {
        if (maxStaleFrames < 0) {
            throw new IllegalArgumentException("maxStaleFrames must be >= 0: " + maxStaleFrames);
        }
        this.maxStaleFrames = maxStaleFrames;
    }

    /**
     * Returns the maximum consecutive cached frames before forcing a refresh when
     * {@link HudStateKey#animatedSpritePresent} is {@code true} (default {@code 10}).
     */
    public int animatedMaxStaleFrames() {
        return animatedMaxStaleFrames;
    }

    /** Sets the maximum consecutive cached frames when an animated sprite is present ({@code >= 0}). */
    public void setAnimatedMaxStaleFrames(int animatedMaxStaleFrames) {
        if (animatedMaxStaleFrames < 0) {
            throw new IllegalArgumentException("animatedMaxStaleFrames must be >= 0: " + animatedMaxStaleFrames);
        }
        this.animatedMaxStaleFrames = animatedMaxStaleFrames;
    }

    /** Returns the active composite {@link BlendMode}. */
    public BlendMode blendMode() {
        return blendMode;
    }

    /** Sets the composite {@link BlendMode}. */
    public void setBlendMode(BlendMode blendMode) {
        this.blendMode = Objects.requireNonNull(blendMode, "blendMode");
    }

    /** Returns the owned {@link HudTarget} for lifecycle inspection. */
    public HudTarget target() {
        return target;
    }

    /** Returns {@code true} when a valid rendered HUD frame is currently cached. */
    public boolean hasCachedFrame() {
        return hasCachedFrame && !dirty && target.isValid();
    }

    /** Returns {@code true} when the cache is marked dirty. */
    public boolean isDirty() {
        return dirty;
    }

    /** Returns the number of consecutive cached frames served since the last redraw. */
    public int framesSinceRedraw() {
        return framesSinceRedraw;
    }

    /**
     * Copies the last successfully rendered {@link HudStateKey} into {@code out}.
     * Returns {@code false} without modifying {@code out} if no frame is cached.
     */
    public boolean copyLastRenderedKey(HudStateKey out) {
        Objects.requireNonNull(out, "out");
        if (!hasCachedFrame()) {
            return false;
        }
        out.copyFrom(lastRenderedKey);
        return true;
    }

    // -----------------------------------------------------------------------
    // Invalidation & lifecycle
    // -----------------------------------------------------------------------

    /** Marks the cached HUD dirty so the next cacheable frame redraws. */
    public void invalidate() {
        this.dirty = true;
        this.hasCachedFrame = false;
        this.framesSinceRedraw = 0;
        this.invalidations++;
    }

    /** Invalidates the cache in response to a resource pack or font reload. */
    public void onResourceReload() {
        invalidate();
    }

    /** Invalidates the cache when unloading or leaving a world (keeps GL handles for reuse). */
    public void onWorldUnload() {
        invalidate();
    }

    /** Invalidates the cache and releases GL handles when unloading or leaving a world. */
    public void onWorldUnload(HudGl gl) {
        invalidate();
        destroy(gl);
    }

    /** Marks the cache dirty when the viewport size differs from the currently allocated target. */
    public void onResize(int width, int height) {
        if (target.isValid() && (target.width() != width || target.height() != height)) {
            invalidate();
        }
    }

    /**
     * Destroys the offscreen HUD framebuffer/texture and releases any internal
     * compositing resources held by {@code gl}. Idempotent: calling twice releases
     * every handle once with zero leaked GL objects.
     */
    public void destroy(HudGl gl) {
        this.dirty = true;
        this.hasCachedFrame = false;
        this.framesSinceRedraw = 0;
        Throwable first = null;
        try {
            target.destroy(gl, diag);
        } catch (Throwable t) {
            first = recordRestoreFailure(diag, "VesselHudCacheBridge.destroy.target", null, first, t);
        }
        if (gl != null) {
            try {
                gl.releaseResources();
            } catch (Throwable t) {
                first = recordRestoreFailure(diag, "VesselHudCacheBridge.destroy.gl", null, first, t);
            }
        }
        if (first != null) {
            throw rethrowUnchecked(first);
        }
    }

    // -----------------------------------------------------------------------
    // Decision helpers (zero-alloc, side-effect-free)
    // -----------------------------------------------------------------------

    /**
     * Evaluates whether {@code key} and {@code gl} must bypass the offscreen HUD cache.
     * Side-effect-free and zero-allocation.
     */
    public BypassReason bypassReason(HudStateKey key, HudGl gl) {
        Objects.requireNonNull(key, "key");
        return evaluateBypassReason(key, enabled, gl, maxFboDim, inExecute);
    }

    /**
     * Evaluates whether the cache must be redrawn for {@code key}.
     * Side-effect-free and zero-allocation.
     */
    public boolean shouldRedraw(HudStateKey key) {
        Objects.requireNonNull(key, "key");
        if (dirty || !hasCachedFrame) {
            return true;
        }
        if (!target.isValid() || target.width() != key.width || target.height() != key.height) {
            return true;
        }
        if (!lastRenderedKey.equalsKey(key)) {
            return true;
        }
        int effectiveMax = effectiveMaxStaleFrames(key.animatedSpritePresent);
        return effectiveMax > 0 && framesSinceRedraw >= effectiveMax;
    }

    /** Returns the effective max stale frame count for the given animated-sprite flag. */
    public int effectiveMaxStaleFrames(boolean animatedSpritePresent) {
        if (!animatedSpritePresent) {
            return maxStaleFrames;
        }
        if (maxStaleFrames == 0) {
            return animatedMaxStaleFrames;
        }
        if (animatedMaxStaleFrames == 0) {
            return maxStaleFrames;
        }
        return Math.min(maxStaleFrames, animatedMaxStaleFrames);
    }

    // -----------------------------------------------------------------------
    // Execution
    // -----------------------------------------------------------------------

    /**
     * Executes one HUD frame using the dirty-tracked offscreen cache.
     *
     * <ul>
     *   <li>If {@link HudStateKey#hideGui} is set, skips drawing and returns {@link Outcome#SKIPPED_HIDDEN}.</li>
     *   <li>If any other bypass condition holds, calls {@code drawVanillaHud} directly and returns {@link Outcome#BYPASSED}.</li>
     *   <li>On a cache hit, binds the cached texture and composites a single quad without invoking {@code drawVanillaHud}.</li>
     *   <li>On a cache miss, ensures the offscreen FBO matches {@code key.width x key.height}, clears
     *       to {@code (0, 0, 0, 0)}, invokes {@code drawVanillaHud}, restores host read/draw FBOs,
     *       viewport, clear color, and blend state in {@code finally}, updates the cached key, and
     *       composites the single quad onto the host FBO.</li>
     * </ul>
     *
     * <p>If {@code drawVanillaHud} throws, the cached key remains invalidated so the next frame
     * retries cleanly, all saved GL state is restored, and the exception is rethrown.
     */
    public Outcome executeHud(HudStateKey key, HudGl gl, Runnable drawVanillaHud) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(drawVanillaHud, "drawVanillaHud");

        BypassReason reason = evaluateBypassReason(key, enabled, gl, maxFboDim, inExecute);
        if (reason.isBypass()) {
            bypasses++;
            if (reason == BypassReason.REENTRANT) {
                logWarn(diag, "HUD_CACHE_REENTRANT", "executeHud called re-entrantly; rendering directly");
            }
            if (hasCachedFrame && framesSinceRedraw < Integer.MAX_VALUE) {
                framesSinceRedraw++;
            }
            if (reason.shouldSkipHud()) {
                skippedHidden++;
                return Outcome.SKIPPED_HIDDEN;
            }
            drawVanillaHud.run();
            return Outcome.BYPASSED;
        }

        inExecute = true;
        try {
            if (!shouldRedraw(key)) {
                compositeQuadWithStateRestore(gl, target.colorTexture(), key.width, key.height);
                hits++;
                if (framesSinceRedraw < Integer.MAX_VALUE) {
                    framesSinceRedraw++;
                }
                return Outcome.CACHE_HIT;
            }

            boolean wasValid = target.isValid();
            int prevW = target.width();
            int prevH = target.height();
            if (!target.ensureSize(gl, key.width, key.height, maxFboDim, diag)) {
                dirty = true;
                hasCachedFrame = false;
                framesSinceRedraw = 0;
                bypasses++;
                drawVanillaHud.run();
                return Outcome.BYPASSED;
            }
            if (wasValid && (prevW != key.width || prevH != key.height)) {
                if (!dirty) {
                    invalidations++;
                }
            }

            renderIntoOffscreenTarget(gl, key.width, key.height, drawVanillaHud);

            lastRenderedKey.copyFrom(key);
            hasCachedFrame = true;
            dirty = false;
            framesSinceRedraw = 0;
            misses++;

            compositeQuadWithStateRestore(gl, target.colorTexture(), key.width, key.height);
            return Outcome.CACHE_MISS;
        } finally {
            inExecute = false;
        }
    }

    private void renderIntoOffscreenTarget(HudGl gl, int width, int height, Runnable drawVanillaHud) {
        int prevDrawFbo = gl.getInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = gl.getInteger(GL_READ_FRAMEBUFFER_BINDING);
        gl.getIntegerv(GL_VIEWPORT, savedViewport);
        int vpX = savedViewport[0];
        int vpY = savedViewport[1];
        int vpW = savedViewport[2];
        int vpH = savedViewport[3];
        gl.getFloatv(GL_COLOR_CLEAR_VALUE, savedClearColor);
        float ccR = savedClearColor[0];
        float ccG = savedClearColor[1];
        float ccB = savedClearColor[2];
        float ccA = savedClearColor[3];
        savedBlend.save(gl, true);
        boolean prevScissor = gl.isEnabled(GL_SCISSOR_TEST);
        gl.getIntegerv(GL_SCISSOR_BOX, savedScissorBox);
        int scX = savedScissorBox[0];
        int scY = savedScissorBox[1];
        int scW = savedScissorBox[2];
        int scH = savedScissorBox[3];
        gl.getBooleanv(GL_COLOR_WRITEMASK, savedColorMask);
        boolean cmR = savedColorMask[0];
        boolean cmG = savedColorMask[1];
        boolean cmB = savedColorMask[2];
        boolean cmA = savedColorMask[3];

        Throwable primary = null;
        try {
            gl.bindFramebuffer(GL_FRAMEBUFFER, target.framebuffer());
            gl.viewport(0, 0, width, height);
            gl.clearColor(0.0f, 0.0f, 0.0f, 0.0f);
            gl.disable(GL_SCISSOR_TEST);
            gl.colorMask(true, true, true, true);
            gl.clear(GL_COLOR_BUFFER_BIT);
            drawVanillaHud.run();
        } catch (Throwable t) {
            this.hasCachedFrame = false;
            this.dirty = true;
            this.framesSinceRedraw = 0;
            primary = t;
            throw rethrowUnchecked(t);
        } finally {
            Throwable restoreFailure = null;
            try {
                gl.colorMask(cmR, cmG, cmB, cmA);
            } catch (Throwable t) {
                restoreFailure = recordRestoreFailure(diag, "executeHud.colorMask", primary, restoreFailure, t);
            }
            try {
                gl.scissor(scX, scY, scW, scH);
            } catch (Throwable t) {
                restoreFailure = recordRestoreFailure(diag, "executeHud.scissorBox", primary, restoreFailure, t);
            }
            try {
                setEnabled(gl, GL_SCISSOR_TEST, prevScissor);
            } catch (Throwable t) {
                restoreFailure = recordRestoreFailure(diag, "executeHud.scissor", primary, restoreFailure, t);
            }
            try {
                gl.clearColor(ccR, ccG, ccB, ccA);
            } catch (Throwable t) {
                restoreFailure = recordRestoreFailure(diag, "executeHud.clearColor", primary, restoreFailure, t);
            }
            restoreFailure = savedBlend.restore(gl, diag, "executeHud.blend", primary, restoreFailure);
            try {
                gl.viewport(vpX, vpY, vpW, vpH);
            } catch (Throwable t) {
                restoreFailure = recordRestoreFailure(diag, "executeHud.viewport", primary, restoreFailure, t);
            }
            try {
                restoreReadDrawFbos(gl, prevReadFbo, prevDrawFbo, diag);
            } catch (Throwable t) {
                restoreFailure = recordRestoreFailure(diag, "executeHud.fbo", primary, restoreFailure, t);
            }
            if (primary == null && restoreFailure != null) {
                this.hasCachedFrame = false;
                this.dirty = true;
                this.framesSinceRedraw = 0;
                throw rethrowUnchecked(restoreFailure);
            }
        }
    }

    private void compositeQuadWithStateRestore(HudGl gl, int texture, int width, int height) {
        BlendMode mode = this.blendMode;
        int prevDrawFbo = gl.getInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = gl.getInteger(GL_READ_FRAMEBUFFER_BINDING);
        savedBlend.save(gl, true);
        int prevActiveTex = gl.getInteger(GL_ACTIVE_TEXTURE);
        gl.activeTexture(GL_TEXTURE0);
        int prevTex2D = gl.getInteger(GL_TEXTURE_BINDING_2D);
        gl.getIntegerv(GL_VIEWPORT, savedViewport);
        int vpX = savedViewport[0];
        int vpY = savedViewport[1];
        int vpW = savedViewport[2];
        int vpH = savedViewport[3];

        Throwable primary = null;
        try {
            gl.bindTexture(GL_TEXTURE_2D, texture);
            gl.viewport(0, 0, width, height);
            savedBlend.applyCompositeBlend(
                    gl, mode.srcFactor(), mode.dstFactor(), mode.srcAlphaFactor(), mode.dstAlphaFactor());
            gl.blitOrCompositeQuad(texture, width, height, mode.srcFactor(), mode.dstFactor());
        } catch (Throwable t) {
            primary = t;
            throw rethrowUnchecked(t);
        } finally {
            Throwable restoreFailure = null;
            try {
                gl.activeTexture(GL_TEXTURE0);
                gl.bindTexture(GL_TEXTURE_2D, prevTex2D);
                gl.activeTexture(prevActiveTex);
            } catch (Throwable t) {
                restoreFailure = recordRestoreFailure(diag, "composite.tex", primary, restoreFailure, t);
            }
            restoreFailure = savedBlend.restore(gl, diag, "composite.blend", primary, restoreFailure);
            try {
                gl.viewport(vpX, vpY, vpW, vpH);
            } catch (Throwable t) {
                restoreFailure = recordRestoreFailure(diag, "composite.viewport", primary, restoreFailure, t);
            }
            try {
                restoreReadDrawFbos(gl, prevReadFbo, prevDrawFbo, diag);
            } catch (Throwable t) {
                restoreFailure = recordRestoreFailure(diag, "composite.fbo", primary, restoreFailure, t);
            }
            if (primary == null && restoreFailure != null) {
                throw rethrowUnchecked(restoreFailure);
            }
        }
    }

    // -----------------------------------------------------------------------
    // Stats
    // -----------------------------------------------------------------------

    /** Returns an immutable snapshot of cache counters. */
    public HudCacheStats stats() {
        return new HudCacheStats(
                hits, misses, bypasses, target.resizeCount(), invalidations, skippedHidden, target.createCount());
    }

    /** Returns the number of cache hits. */
    public long hits() {
        return hits;
    }

    /** Returns the number of cache misses. */
    public long misses() {
        return misses;
    }

    /** Returns the number of bypassed frames (including hidden-HUD frames). */
    public long bypasses() {
        return bypasses;
    }

    /** Returns the number of offscreen target resizes. */
    public long resizes() {
        return target.resizeCount();
    }

    /** Returns the number of invalidations. */
    public long invalidations() {
        return invalidations;
    }

    /** Returns the number of hidden-HUD skipped frames. */
    public long skippedHidden() {
        return skippedHidden;
    }

    /** Returns {@code hits / (hits + misses)}, or {@code 0.0} when no cacheable frames ran. */
    public double hitRate() {
        long attempts = hits + misses;
        return attempts == 0L ? 0.0 : (double) hits / (double) attempts;
    }

    /** Resets frame statistics counters without disturbing the cached texture or target. */
    public void resetStats() {
        this.hits = 0L;
        this.misses = 0L;
        this.bypasses = 0L;
        this.invalidations = 0L;
        this.skippedHidden = 0L;
    }

    // -----------------------------------------------------------------------
    // Internal helpers
    // -----------------------------------------------------------------------

    private static BypassReason evaluateBypassReason(
            HudStateKey key, boolean enabled, HudGl gl, int maxFboDim, boolean reentrant) {
        BypassReason reason = evaluateBypassReason(key, enabled, gl != null, maxFboDim, reentrant);
        if (reason == BypassReason.NONE && !gl.isSupported()) {
            return BypassReason.GL_UNAVAILABLE;
        }
        return reason;
    }

    private static BypassReason evaluateBypassReason(
            HudStateKey key, boolean enabled, boolean glAvailable, int maxFboDim, boolean reentrant) {
        if (key.hideGui) {
            return BypassReason.HIDE_GUI;
        }
        if (reentrant) {
            return BypassReason.REENTRANT;
        }
        if (!enabled) {
            return BypassReason.DISABLED;
        }
        if (key.screenOpen) {
            return BypassReason.SCREEN_OPEN;
        }
        if (key.debugOverlayOpen) {
            return BypassReason.DEBUG_OVERLAY_OPEN;
        }
        if (key.chatOpen) {
            return BypassReason.CHAT_OPEN;
        }
        if (key.inPortal) {
            return BypassReason.IN_PORTAL;
        }
        if (key.hitFlashActive) {
            return BypassReason.HIT_FLASH_ACTIVE;
        }
        if (key.width < MIN_FBO_DIM || key.height < MIN_FBO_DIM) {
            return BypassReason.INVALID_DIMENSIONS;
        }
        if (key.width > maxFboDim || key.height > maxFboDim) {
            return BypassReason.MAX_FBO_DIM_EXCEEDED;
        }
        if (!glAvailable) {
            return BypassReason.GL_UNAVAILABLE;
        }
        return BypassReason.NONE;
    }

    private static int canonicalFloatBits(float v) {
        return v == 0.0f ? 0 : Float.floatToIntBits(v);
    }

    private static void validateMaxFboDim(int maxFboDim) {
        if (maxFboDim < MIN_FBO_DIM || maxFboDim > MAX_FBO_DIM) {
            throw new IllegalArgumentException(
                    "maxFboDim must be in [" + MIN_FBO_DIM + ", " + MAX_FBO_DIM + "]: " + maxFboDim);
        }
    }

    private static void validateDimensions(int width, int height, int maxFboDim) {
        if (width < MIN_FBO_DIM || height < MIN_FBO_DIM || width > maxFboDim || height > maxFboDim) {
            throw new IllegalArgumentException(
                    "HUD dimensions must be in [" + MIN_FBO_DIM + ", " + maxFboDim + "]: "
                            + width + "x" + height);
        }
    }

    private static void setEnabled(HudGl gl, int cap, boolean enabled) {
        if (enabled) {
            gl.enable(cap);
        } else {
            gl.disable(cap);
        }
    }

    private static void setEnabledIndexed(HudGl gl, int cap, int index, boolean enabled) {
        if (enabled) {
            gl.enablei(cap, index);
        } else {
            gl.disablei(cap, index);
        }
    }

    private static final class SavedBlendState {
        private int rawMaxDrawBuffers;
        private int enableCount;
        private boolean scalarEnabled;
        private boolean[] slotEnabled = new boolean[0];
        private int funcCount;
        private int scalarSrcRgb;
        private int scalarDstRgb;
        private int scalarSrcAlpha;
        private int scalarDstAlpha;
        private int[] slotFactors = new int[0];

        void save(HudGl gl, boolean separateScalarFactors) {
            this.rawMaxDrawBuffers = 0;
            this.enableCount = 0;
            this.funcCount = 0;
            boolean idxEnable = gl.supportsIndexedEnable();
            boolean idxFunc = gl.supportsIndexedBlendFunc();
            int rawMax = 0;
            if (idxEnable || idxFunc) {
                rawMax = gl.getInteger(GL_MAX_DRAW_BUFFERS);
                this.rawMaxDrawBuffers = rawMax;
            }
            if (idxEnable && rawMax > 0) {
                int count = Math.min(rawMax, MAX_INDEXED_BLEND_BUFFERS);
                boolean[] slots = this.slotEnabled;
                if (slots.length < count) {
                    slots = new boolean[count];
                    this.slotEnabled = slots;
                }
                for (int i = 0; i < count; i++) {
                    slots[i] = gl.isEnabledi(GL_BLEND, i);
                }
                this.enableCount = count;
            } else {
                this.scalarEnabled = gl.isEnabled(GL_BLEND);
            }
            if (idxFunc && rawMax > 0) {
                int count = Math.min(rawMax, MAX_INDEXED_BLEND_BUFFERS);
                int needed = count * 4;
                int[] factors = this.slotFactors;
                if (factors.length < needed) {
                    factors = new int[needed];
                    this.slotFactors = factors;
                }
                for (int i = 0; i < count; i++) {
                    int off = i * 4;
                    factors[off] = gl.getIntegeri(GL_BLEND_SRC_RGB, i);
                    factors[off + 1] = gl.getIntegeri(GL_BLEND_DST_RGB, i);
                    factors[off + 2] = gl.getIntegeri(GL_BLEND_SRC_ALPHA, i);
                    factors[off + 3] = gl.getIntegeri(GL_BLEND_DST_ALPHA, i);
                }
                this.funcCount = count;
            } else if (separateScalarFactors) {
                this.scalarSrcRgb = gl.getInteger(GL_BLEND_SRC_RGB);
                this.scalarDstRgb = gl.getInteger(GL_BLEND_DST_RGB);
                this.scalarSrcAlpha = gl.getInteger(GL_BLEND_SRC_ALPHA);
                this.scalarDstAlpha = gl.getInteger(GL_BLEND_DST_ALPHA);
            } else {
                int src = gl.getInteger(GL_BLEND_SRC);
                int dst = gl.getInteger(GL_BLEND_DST);
                this.scalarSrcRgb = src;
                this.scalarDstRgb = dst;
                this.scalarSrcAlpha = src;
                this.scalarDstAlpha = dst;
            }
        }

        void applyCompositeBlend(HudGl gl, int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
            if (this.enableCount > 0 && this.enableCount < this.rawMaxDrawBuffers) {
                for (int i = 0; i < this.enableCount; i++) {
                    gl.enablei(GL_BLEND, i);
                }
            } else {
                gl.enable(GL_BLEND);
            }
            if (this.funcCount > 0 && this.funcCount < this.rawMaxDrawBuffers) {
                for (int i = 0; i < this.funcCount; i++) {
                    gl.blendFuncSeparatei(i, srcRgb, dstRgb, srcAlpha, dstAlpha);
                }
            } else {
                gl.blendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
            }
        }

        Throwable restore(
                HudGl gl, HostDiagRing diag, String site, Throwable primary, Throwable firstRestore) {
            Throwable restoreFailure = firstRestore;
            if (this.funcCount > 0) {
                int[] factors = this.slotFactors;
                for (int i = 0; i < this.funcCount; i++) {
                    int off = i * 4;
                    try {
                        gl.blendFuncSeparatei(i, factors[off], factors[off + 1], factors[off + 2], factors[off + 3]);
                    } catch (Throwable t) {
                        restoreFailure = recordRestoreFailure(
                                diag, site + ".func[" + i + "]", primary, restoreFailure, t);
                    }
                }
            } else {
                try {
                    gl.blendFuncSeparate(
                            this.scalarSrcRgb, this.scalarDstRgb, this.scalarSrcAlpha, this.scalarDstAlpha);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(
                            diag, site + ".func", primary, restoreFailure, t);
                }
            }
            if (this.enableCount > 0) {
                boolean[] slots = this.slotEnabled;
                for (int i = 0; i < this.enableCount; i++) {
                    try {
                        setEnabledIndexed(gl, GL_BLEND, i, slots[i]);
                    } catch (Throwable t) {
                        restoreFailure = recordRestoreFailure(
                                diag, site + ".enable[" + i + "]", primary, restoreFailure, t);
                    }
                }
            } else {
                try {
                    setEnabled(gl, GL_BLEND, this.scalarEnabled);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(
                            diag, site + ".enable", primary, restoreFailure, t);
                }
            }
            return restoreFailure;
        }
    }

    private static final class IndexedBlendHandles {
        private static final int MODE_NONE = 0;
        private static final int MODE_CORE = 1;
        private static final int MODE_EXT = 2;

        private static final MethodType BOOL_INT_INT = MethodType.methodType(boolean.class, int.class, int.class);
        private static final MethodType VOID_INT_INT = MethodType.methodType(void.class, int.class, int.class);
        private static final MethodType INT_INT_INT = MethodType.methodType(int.class, int.class, int.class);
        private static final MethodType VOID_FIVE_INTS = MethodType.methodType(
                void.class, int.class, int.class, int.class, int.class, int.class);

        private final MethodHandle coreIsEnabledi;
        private final MethodHandle coreEnablei;
        private final MethodHandle coreDisablei;
        private final MethodHandle coreGetIntegeri;
        private final String coreGetIntegeriName;
        private final MethodHandle extIsEnabledi;
        private final MethodHandle extEnablei;
        private final MethodHandle extDisablei;
        private final MethodHandle extGetIntegeri;
        private final MethodHandle coreBlendFuncSepi;
        private final MethodHandle arbBlendFuncSepi;
        private final HudCapProbe capProbe;
        private final String prefix;
        private final HostDiagRing diag;

        private IndexedBlendHandles(
                MethodHandle coreIsEnabledi,
                MethodHandle coreEnablei,
                MethodHandle coreDisablei,
                MethodHandle coreGetIntegeri,
                String coreGetIntegeriName,
                MethodHandle extIsEnabledi,
                MethodHandle extEnablei,
                MethodHandle extDisablei,
                MethodHandle extGetIntegeri,
                MethodHandle coreBlendFuncSepi,
                MethodHandle arbBlendFuncSepi,
                HudCapProbe capProbe,
                String prefix,
                HostDiagRing diag) {
            this.coreIsEnabledi = coreIsEnabledi;
            this.coreEnablei = coreEnablei;
            this.coreDisablei = coreDisablei;
            this.coreGetIntegeri = coreGetIntegeri;
            this.coreGetIntegeriName = coreGetIntegeriName;
            this.extIsEnabledi = extIsEnabledi;
            this.extEnablei = extEnablei;
            this.extDisablei = extDisablei;
            this.extGetIntegeri = extGetIntegeri;
            this.coreBlendFuncSepi = coreBlendFuncSepi;
            this.arbBlendFuncSepi = arbBlendFuncSepi;
            this.capProbe = capProbe;
            this.prefix = prefix;
            this.diag = diag;
        }

        static IndexedBlendHandles bind(
                MethodHandles.Lookup pub,
                Class<?> gl30,
                String coreGetIntName,
                Class<?> extDrawBuffers2,
                Class<?> gl40,
                Class<?> arbDrawBuffersBlend,
                HudCapProbe capProbe,
                String prefix,
                HostDiagRing diag) {
            MethodHandle cIs = gl30 != null ? findStaticOptional(pub, gl30, "glIsEnabledi", BOOL_INT_INT) : null;
            MethodHandle cEn = gl30 != null ? findStaticOptional(pub, gl30, "glEnablei", VOID_INT_INT) : null;
            MethodHandle cDis = gl30 != null ? findStaticOptional(pub, gl30, "glDisablei", VOID_INT_INT) : null;
            if (cIs == null || cEn == null || cDis == null) {
                cIs = null;
                cEn = null;
                cDis = null;
            }
            MethodHandle cGetInt = gl30 != null ? findStaticOptional(pub, gl30, coreGetIntName, INT_INT_INT) : null;

            MethodHandle eIs = extDrawBuffers2 != null
                    ? findStaticOptional(pub, extDrawBuffers2, "glIsEnabledIndexedEXT", BOOL_INT_INT) : null;
            MethodHandle eEn = extDrawBuffers2 != null
                    ? findStaticOptional(pub, extDrawBuffers2, "glEnableIndexedEXT", VOID_INT_INT) : null;
            MethodHandle eDis = extDrawBuffers2 != null
                    ? findStaticOptional(pub, extDrawBuffers2, "glDisableIndexedEXT", VOID_INT_INT) : null;
            if (eIs == null || eEn == null || eDis == null) {
                eIs = null;
                eEn = null;
                eDis = null;
            }
            MethodHandle eGetInt = extDrawBuffers2 != null
                    ? findStaticOptional(pub, extDrawBuffers2, "glGetIntegerIndexedEXT", INT_INT_INT) : null;

            MethodHandle cBlend = gl40 != null
                    ? findStaticOptional(pub, gl40, "glBlendFuncSeparatei", VOID_FIVE_INTS) : null;
            MethodHandle aBlend = arbDrawBuffersBlend != null
                    ? findStaticOptional(pub, arbDrawBuffersBlend, "glBlendFuncSeparateiARB", VOID_FIVE_INTS) : null;

            if (cIs == null && eIs == null && ((cGetInt == null && eGetInt == null) || (cBlend == null && aBlend == null))) {
                return null;
            }
            return new IndexedBlendHandles(
                    cIs, cEn, cDis, cGetInt, coreGetIntName,
                    eIs, eEn, eDis, eGetInt,
                    cBlend, aBlend, capProbe, prefix, diag);
        }

        private int selectEnableMode() {
            Object caps = capProbe.tryGetCapabilities();
            if (caps == null) {
                return MODE_NONE;
            }
            if (coreIsEnabledi != null && capProbe.openGl30(caps)) {
                return MODE_CORE;
            }
            if (extIsEnabledi != null && capProbe.extDrawBuffers2(caps)) {
                return MODE_EXT;
            }
            return MODE_NONE;
        }

        private MethodHandle selectGetIntegeri(Object caps) {
            if (caps == null) {
                return null;
            }
            if (coreGetIntegeri != null && capProbe.openGl30(caps)) {
                return coreGetIntegeri;
            }
            if (extGetIntegeri != null && capProbe.extDrawBuffers2(caps)) {
                return extGetIntegeri;
            }
            return null;
        }

        private MethodHandle selectBlendFuncSepi(Object caps) {
            if (caps == null) {
                return null;
            }
            if (coreBlendFuncSepi != null && capProbe.openGl40(caps)) {
                return coreBlendFuncSepi;
            }
            if (arbBlendFuncSepi != null && capProbe.arbDrawBuffersBlend(caps)) {
                return arbBlendFuncSepi;
            }
            return null;
        }

        boolean supportsEnable() {
            return selectEnableMode() != MODE_NONE;
        }

        boolean supportsBlendFunc() {
            Object caps = capProbe.tryGetCapabilities();
            return selectGetIntegeri(caps) != null && selectBlendFuncSepi(caps) != null;
        }

        boolean isEnabledi(int cap, int index) {
            int mode = selectEnableMode();
            MethodHandle h = mode == MODE_CORE ? coreIsEnabledi : (mode == MODE_EXT ? extIsEnabledi : null);
            if (h == null) {
                throw new UnsupportedOperationException(prefix + " indexed capability queries are unsupported");
            }
            try {
                return (boolean) h.invokeExact(cap, index);
            } catch (Throwable t) {
                String name = mode == MODE_CORE ? ".glIsEnabledi" : ".glIsEnabledIndexedEXT";
                throw wrapGlFailure(diag, prefix + name, t);
            }
        }

        void enablei(int cap, int index) {
            int mode = selectEnableMode();
            MethodHandle h = mode == MODE_CORE ? coreEnablei : (mode == MODE_EXT ? extEnablei : null);
            if (h == null) {
                throw new UnsupportedOperationException(prefix + " indexed capability toggles are unsupported");
            }
            try {
                h.invokeExact(cap, index);
            } catch (Throwable t) {
                String name = mode == MODE_CORE ? ".glEnablei" : ".glEnableIndexedEXT";
                throw wrapGlFailure(diag, prefix + name, t);
            }
        }

        void disablei(int cap, int index) {
            int mode = selectEnableMode();
            MethodHandle h = mode == MODE_CORE ? coreDisablei : (mode == MODE_EXT ? extDisablei : null);
            if (h == null) {
                throw new UnsupportedOperationException(prefix + " indexed capability toggles are unsupported");
            }
            try {
                h.invokeExact(cap, index);
            } catch (Throwable t) {
                String name = mode == MODE_CORE ? ".glDisablei" : ".glDisableIndexedEXT";
                throw wrapGlFailure(diag, prefix + name, t);
            }
        }

        int getIntegeri(int pname, int index) {
            MethodHandle h = selectGetIntegeri(capProbe.tryGetCapabilities());
            if (h == null) {
                throw new UnsupportedOperationException(prefix + " indexed integer queries are unsupported");
            }
            try {
                return (int) h.invokeExact(pname, index);
            } catch (Throwable t) {
                String name = h == coreGetIntegeri ? "." + coreGetIntegeriName : ".glGetIntegerIndexedEXT";
                throw wrapGlFailure(diag, prefix + name, t);
            }
        }

        void blendFuncSeparatei(int buf, int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
            MethodHandle h = selectBlendFuncSepi(capProbe.tryGetCapabilities());
            if (h == null) {
                throw new UnsupportedOperationException(prefix + " indexed blend factors are unsupported");
            }
            try {
                h.invokeExact(buf, srcRgb, dstRgb, srcAlpha, dstAlpha);
            } catch (Throwable t) {
                String name = h == coreBlendFuncSepi ? ".glBlendFuncSeparatei" : ".glBlendFuncSeparateiARB";
                throw wrapGlFailure(diag, prefix + name, t);
            }
        }
    }

    private static void restoreReadDrawFbos(HudGl gl, int savedReadFbo, int savedDrawFbo, HostDiagRing diag) {
        if (savedReadFbo == savedDrawFbo) {
            if (gl.getInteger(GL_DRAW_FRAMEBUFFER_BINDING) != savedDrawFbo
                    || gl.getInteger(GL_READ_FRAMEBUFFER_BINDING) != savedReadFbo) {
                gl.bindFramebuffer(GL_FRAMEBUFFER, savedDrawFbo);
            }
            return;
        }
        Throwable first = null;
        try {
            gl.bindFramebuffer(GL_READ_FRAMEBUFFER, savedReadFbo);
        } catch (Throwable t) {
            first = recordRestoreFailure(diag, "restoreReadDrawFbos.read", null, first, t);
        }
        try {
            gl.bindFramebuffer(GL_DRAW_FRAMEBUFFER, savedDrawFbo);
        } catch (Throwable t) {
            first = recordRestoreFailure(diag, "restoreReadDrawFbos.draw", null, first, t);
        }
        if (first != null) {
            throw rethrowUnchecked(first);
        }
    }

    private static void readBooleans(
            MethodHandle handle,
            ByteBuffer scratch,
            int pname,
            boolean[] out,
            HostDiagRing diag,
            String callName) {
        int count = Math.min(out.length, scratch.capacity());
        scratch.clear();
        for (int i = 0; i < count; i++) {
            scratch.put(i, (byte) 0);
        }
        try {
            handle.invokeExact(pname, scratch);
        } catch (Throwable t) {
            throw wrapGlFailure(diag, callName, t);
        }
        for (int i = 0; i < count; i++) {
            out[i] = scratch.get(i) != 0;
        }
    }

    private static Class<?> loadClassOptional(String name, ClassLoader loader) {
        try {
            return Class.forName(name, false, loader);
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    private static final class FboOps {
        final MethodHandle gen;
        final MethodHandle delete;
        final MethodHandle bind;
        final MethodHandle framebufferTexture2D;
        final MethodHandle checkStatus;

        private FboOps(
                MethodHandle gen,
                MethodHandle delete,
                MethodHandle bind,
                MethodHandle framebufferTexture2D,
                MethodHandle checkStatus) {
            this.gen = gen;
            this.delete = delete;
            this.bind = bind;
            this.framebufferTexture2D = framebufferTexture2D;
            this.checkStatus = checkStatus;
        }

        static FboOps bind(MethodHandles.Lookup pub, Class<?> owner, String suffix) {
            if (owner == null) {
                return null;
            }
            MethodHandle gen = findStaticOptional(
                    pub, owner, "glGenFramebuffers" + suffix, MethodType.methodType(int.class));
            MethodHandle delete = findStaticOptional(
                    pub, owner, "glDeleteFramebuffers" + suffix, MethodType.methodType(void.class, int.class));
            MethodHandle bind = findStaticOptional(
                    pub, owner, "glBindFramebuffer" + suffix,
                    MethodType.methodType(void.class, int.class, int.class));
            MethodHandle fbTex2D = findStaticOptional(
                    pub, owner, "glFramebufferTexture2D" + suffix,
                    MethodType.methodType(void.class, int.class, int.class, int.class, int.class, int.class));
            MethodHandle check = findStaticOptional(
                    pub, owner, "glCheckFramebufferStatus" + suffix, MethodType.methodType(int.class, int.class));
            if (gen == null || delete == null || bind == null || fbTex2D == null || check == null) {
                return null;
            }
            return new FboOps(gen, delete, bind, fbTex2D, check);
        }
    }

    private static final class HudCapProbe {
        private final MethodHandle getCapabilities;
        private final MethodHandle openGl14;
        private final MethodHandle openGl20;
        private final MethodHandle openGl30;
        private final MethodHandle openGl32;
        private final MethodHandle openGl33;
        private final MethodHandle openGl40;
        private final MethodHandle arbFbo;
        private final MethodHandle extFbo;
        private final MethodHandle extFboBlit;
        private final MethodHandle arbSampler;
        private final MethodHandle extDrawBuffers2;
        private final MethodHandle arbDrawBuffersBlend;
        private final HostDiagRing diag;

        private HudCapProbe(
                MethodHandle getCapabilities,
                MethodHandle openGl14,
                MethodHandle openGl20,
                MethodHandle openGl30,
                MethodHandle openGl32,
                MethodHandle openGl33,
                MethodHandle openGl40,
                MethodHandle arbFbo,
                MethodHandle extFbo,
                MethodHandle extFboBlit,
                MethodHandle arbSampler,
                MethodHandle extDrawBuffers2,
                MethodHandle arbDrawBuffersBlend,
                HostDiagRing diag) {
            this.getCapabilities = getCapabilities;
            this.openGl14 = openGl14;
            this.openGl20 = openGl20;
            this.openGl30 = openGl30;
            this.openGl32 = openGl32;
            this.openGl33 = openGl33;
            this.openGl40 = openGl40;
            this.arbFbo = arbFbo;
            this.extFbo = extFbo;
            this.extFboBlit = extFboBlit;
            this.arbSampler = arbSampler;
            this.extDrawBuffers2 = extDrawBuffers2;
            this.arbDrawBuffersBlend = arbDrawBuffersBlend;
            this.diag = diag;
        }

        static HudCapProbe create(MethodHandles.Lookup pub, Class<?> glOrCtxClass, HostDiagRing diag) {
            if (glOrCtxClass == null) {
                return null;
            }
            java.lang.reflect.Method method;
            try {
                method = glOrCtxClass.getMethod("getCapabilities");
            } catch (NoSuchMethodException | LinkageError e) {
                return null;
            }
            Class<?> capsClass = method.getReturnType();
            if (capsClass == null || capsClass.isPrimitive()) {
                return null;
            }
            MethodHandle rawGet = findStaticOptional(
                    pub, glOrCtxClass, "getCapabilities", MethodType.methodType(capsClass));
            if (rawGet == null) {
                return null;
            }
            MethodHandle getCapsObj = rawGet.asType(MethodType.methodType(Object.class));
            return new HudCapProbe(
                    getCapsObj,
                    findGetterOptional(pub, capsClass, "OpenGL14"),
                    findGetterOptional(pub, capsClass, "OpenGL20"),
                    findGetterOptional(pub, capsClass, "OpenGL30"),
                    findGetterOptional(pub, capsClass, "OpenGL32"),
                    findGetterOptional(pub, capsClass, "OpenGL33"),
                    findGetterOptional(pub, capsClass, "OpenGL40"),
                    findGetterOptional(pub, capsClass, "GL_ARB_framebuffer_object"),
                    findGetterOptional(pub, capsClass, "GL_EXT_framebuffer_object"),
                    findGetterOptional(pub, capsClass, "GL_EXT_framebuffer_blit"),
                    findGetterOptional(pub, capsClass, "GL_ARB_sampler_objects"),
                    findGetterOptional(pub, capsClass, "GL_EXT_draw_buffers2"),
                    findGetterOptional(pub, capsClass, "GL_ARB_draw_buffers_blend"),
                    diag);
        }

        private static MethodHandle findGetterOptional(
                MethodHandles.Lookup pub, Class<?> capsClass, String fieldName) {
            try {
                MethodHandle raw = pub.findGetter(capsClass, fieldName, boolean.class);
                return raw.asType(MethodType.methodType(boolean.class, Object.class));
            } catch (NoSuchFieldException | IllegalAccessException | LinkageError e) {
                return null;
            }
        }

        Object tryGetCapabilities() {
            try {
                return getCapabilities.invokeExact();
            } catch (RuntimeException e) {
                // LWJGL 2 (RuntimeException) and LWJGL 3 (IllegalStateException) throw without a current context.
                return null;
            } catch (Throwable t) {
                if (t instanceof Error) {
                    throw (Error) t;
                }
                logWarn(diag, "HUD_CAPS_PROBE_FAILED", "OpenGL capability probe failed: " + t);
                return null;
            }
        }

        boolean openGl14(Object caps) {
            return readFlag(openGl14, caps);
        }

        boolean openGl20(Object caps) {
            return readFlag(openGl20, caps);
        }

        boolean openGl30(Object caps) {
            return readFlag(openGl30, caps);
        }

        boolean openGl32(Object caps) {
            return readFlag(openGl32, caps);
        }

        boolean openGl33(Object caps) {
            return readFlag(openGl33, caps);
        }

        boolean openGl40(Object caps) {
            return readFlag(openGl40, caps);
        }

        boolean arbFbo(Object caps) {
            return readFlag(arbFbo, caps);
        }

        boolean extFbo(Object caps) {
            return readFlag(extFbo, caps);
        }

        boolean extFboBlit(Object caps) {
            return readFlag(extFboBlit, caps);
        }

        boolean arbSampler(Object caps) {
            return readFlag(arbSampler, caps);
        }

        boolean extDrawBuffers2(Object caps) {
            return readFlag(extDrawBuffers2, caps);
        }

        boolean arbDrawBuffersBlend(Object caps) {
            return readFlag(arbDrawBuffersBlend, caps);
        }

        private boolean readFlag(MethodHandle getter, Object caps) {
            if (getter == null || caps == null) {
                return false;
            }
            try {
                return (boolean) getter.invokeExact(caps);
            } catch (Throwable t) {
                if (t instanceof Error) {
                    throw (Error) t;
                }
                logWarn(diag, "HUD_CAPS_FLAG_FAILED", "OpenGL capability flag read failed: " + t);
                return false;
            }
        }
    }

    private static MethodHandle findStaticOptional(
            MethodHandles.Lookup lookup, Class<?> owner, String name, MethodType type) {
        try {
            return lookup.findStatic(owner, name, type);
        } catch (NoSuchMethodException | IllegalAccessException | LinkageError e) {
            return null;
        }
    }

    private static Throwable recordRestoreFailure(
            HostDiagRing diag, String site, Throwable primary, Throwable firstRestore, Throwable t) {
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
        logWarn(diag, "HUD_RESTORE_FAILED", site + " failed: " + t);
        if (primary != null) {
            if (primary != t) {
                primary.addSuppressed(t);
            }
            return firstRestore;
        }
        if (firstRestore != null) {
            if (firstRestore != t) {
                firstRestore.addSuppressed(t);
            }
            return firstRestore;
        }
        return t;
    }

    private static RuntimeException wrapGlFailure(HostDiagRing diag, String callName, Throwable t) {
        if (t instanceof Error) {
            throw (Error) t;
        }
        logWarn(diag, "HUD_GL_CALL_FAILED", callName + " failed: " + t);
        if (t instanceof RuntimeException) {
            return (RuntimeException) t;
        }
        return new IllegalStateException(callName + " failed", t);
    }

    private static RuntimeException rethrowUnchecked(Throwable t) {
        if (t instanceof Error) {
            throw (Error) t;
        }
        if (t instanceof RuntimeException) {
            return (RuntimeException) t;
        }
        return new IllegalStateException("Unexpected HUD cache failure", t);
    }

    private static void logInfo(HostDiagRing diag, String code, String message) {
        if (diag != null) {
            diag.info(code, message);
        }
    }

    private static void logWarn(HostDiagRing diag, String code, String message) {
        if (diag != null) {
            diag.warn(code, message);
        }
    }
}
