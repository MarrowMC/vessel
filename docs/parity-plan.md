# Marrow Standalone Performance Parity Plan

> **Status:** Draft specification (snapshot verified against workspace commit `6585ead`, 2026-12-22). Live workspace counts and host layout have since moved to `84` packages on `Tier 0..7` and unified multi-release `host-core` (no Java LOC cap); see `MARROW_ARCHITECTURE.md` for current counts.
> **Scope:** Bring standalone Marrow on unmodified vanilla Minecraft (`1.7.10`, `1.21.1`, and `26.1.2`) to full FPS, RAM, and cold-startup parity with NeoForge, Fabric, and GTNH `Angelica` performance stacks, without Mixin, ASM, or any third-party mod loader.
> **Release Gates:** Directly gates `BLK-010` (standalone benchmarks/media) and `BLK-009` (pure vanilla `1.7.10` standalone host without Forge or LWJGL3ify) in `site/docs/ledgers/BLOCKERS.md`. All unmeasured standalone cells remain `null` until captured on idle hardware.

---

## Executive Summary (BLUF)

Prior `Bloodstream 1.21.1` FPS receipts (`tests/bench/receipts/rtx5070ti_fps.json` and `tests/bench/receipts/m4_air_fps.json`) **did not measure standalone Marrow on unmodified vanilla Minecraft**. Both runs executed inside **NeoForge** alongside **four third-party performance mods** (`Sodium`, `ImmediatelyFast`, `FerriteCore`, and `ModernFix`). On `adais`, `bench/launch_win.ps1` also ran NeoForge `21.1.250` (not `21.1.222` as logged on `air`), recorded `nativeActive: false`, ran `N=1` trials, and left `bloodstream-neoforge-1.0.0.jar` loaded inside the Iris arm as the harness.

Those receipts therefore measure **Bloodstream vs Iris shader cost on top of NeoForge + 4 perf mods**, not standalone Marrow baseline speed.

This plan closes the gap in four concrete steps:

1. **Enforce a strict license boundary** across every inspected performance mod JAR (verified read-only via `ZipFile.OpenRead`):
   - **Direct 1:1 port to Blood allowed** (static analysis + direct translation, preserving upstream `LICENSE` and copyright notice; untrusted static text, never executed): verified `MIT`, `BSD`, `Apache-2.0`, `CC0`, or `Unlicense` code only (`FerriteCore`, `C2ME` own submods, `Dynamic FPS` code only, `Reese's Sodium Options`, plus optional `1.7.10` `BugTorch`, `CoreTweaks`, `FoamFix` after nested-file audit; `BadOptimizations` is `ISC`, pending explicit allow-list confirmation).
   - **Strictly original clean-room Blood only** (zero upstream code copied; public algorithms only): `PolyForm Shield 1.0.0` (`Sodium`), `LGPL-3.0` (`ImmediatelyFast`, `ModernFix`, `Lithium`, `Sodium Extra`, `Iris`, `Continuity`, `Distant Horizons`, `Angelica`, `Celeritas`, `ArchaicFix`, `NotFine`, `Hodgepodge`, `GTNHLib`, `LWJGL3ify`), `GPL-3.0` (`MoreCulling`), `tr7zw Protective License` (`EntityCulling`), and **`MPL-2.0` (`zfastnoise`)** (weak copyleft, not permissive).
2. **Wire Marrow's existing native engine into Minecraft's render and tick loops** and remove the `ChunkRenderer` / `gl_dispatch.c` bottlenecks (currently 0 references from `packages/runtime` or `host` to `packages/engine/chunk`).
3. **Ship 6 ranked Tier-5 performance mods** (`perf_terrain`, `perf_batch`, `perf_memory`, `perf_startup`, `perf_cull`, `perf_sim`) plus 2 verified-MIT companion mods (`perf_worldgen`, `perf_idle`), integrating clean-room versions of `Angelica`'s top `1.7.10` optimizations and `Iris`'s shader-pass optimizations, using minimal Java 25 `java.lang.classfile.ClassFile` hooks on `1.21.1` and `26.1.2` (and standalone `1.7.10` once `BLK-009` closes).
4. **Prove parity honestly** via a Blood-first `marrow bench-ab` runner across Arms A-F (`1.21.1`), Arms G-H (`26.1.2`), and Arms I-K (`1.7.10` vanilla vs Marrow vs GTNH `Angelica`), plus a strict `1:1` pixel-diff E2E contract for all 5 ported content mods (`<= 0.002` full-frame MAE; `0.000` to `0.001` cropped GUI/HUD MAE).

---

## 0. Audit of Prior Receipts (What Happened & Confounds)

Before setting targets, every confound found in the existing receipts and benchmark scripts is recorded verbatim from disk:

| Artifact | Verified Finding | Impact on Claims |
|---|---|---|
| `bench/launch_win.ps1` (lines 110-127) | Unconditionally copies all 4 perf JARs (`sodium`, `ImmediatelyFast`, `ferritecore`, `modernfix`) into `$GameDir\mods` in both `bloodstream` and `iris` modes. | Every `adais` run included Sodium's renderer, not vanilla or Marrow. |
| `bench/launch_win.ps1` (lines 119-121) | In `iris` mode, also stages `bloodstream-neoforge-1.0.0.jar` alongside `iris-neoforge-1.8.12+mc1.21.1.jar` as the benchmark driver. | Iris arm was not free of Bloodstream's mod/mixin footprint. |
| `bench/mc-run/logs/latest.log` vs `m4_air_fps.json` | `adais` ran **NeoForge `21.1.250`** (OpenJDK `21.0.7+6-LTS`, LWJGL `3.3.3`, RTX 5070 Ti GL `4.6.0 NVIDIA 617.42`). `m4_air_fps.json` recorded **NeoForge `21.1.222`**. `rtx5070ti_fps.json` omitted the NeoForge minor version. | Cross-machine loader versions did not match 1:1. |
| `bench/all-mods/` vs PrismLauncher `Bloodstream 1.21.1` | All 5 shared JARs (`bloodstream`, `ferritecore`, `ImmediatelyFast`, `modernfix`, `sodium`) have byte-identical SHA-256 digests in both directories. | Confirms the PrismLauncher instance and `bench/` harness used the exact same 4 perf JARs. |
| `rtx5070ti_fps.json` (`caveats`) | `native_active` was **`false`** on all Bloodstream 1.0.0 runs (Java UBO evaluator path, not `marrow.dll`). | Did not exercise the native Blood shader runtime. |
| `rtx5070ti_fps.json` (`caveats`) | `1920x1080` Bloodstream was pulled from `bench/mc-run/out/sanity` (`warmup=25, frames=80, screenshots=true`), while `3440x1440` Bloodstream came from `adais-bench` (`warmup=30, frames=100, screenshots=false`), and Iris ran `warmup=25, frames=80`. | Mismatched sessions, warmup counts, and sample windows. Caused `3440x1421` vanilla-slot0 (`2134.89` avg FPS) to appear faster than `1920x1080` (`1679.54` avg FPS). |
| `rtx5070ti_fps.json` (`caveats`) | Requested `3440x1440` windowed clamped to actual GL framebuffer **`3440x1421`** on Windows (titlebar/border). `iris_3440x1440_rd32` is `null`. | Not true `3440x1440`; `rd=32` Iris comparison incomplete. |
| `m4_air_fps.json` (`cool_idle_1080p_4mod`) | `local_receipt_present: false` (`source_status: recorded_from_air_host_run_no_local_json`). Raw JSONs sit on `air`, not in `bench/`. | Not independently reproducible from repo disk yet. |
| `bench/launch_win.ps1` (audio & options) | Did not set `ALSOFT_DRIVERS=null`. Default `options.txt` only wrote 5 keys (`version:3955`, `enableVsync:false`, `maxFps:260`, `renderDistance:12`, `guiScale:2`). Missing `soundCategory_master:0.0`, `tutorialStep:none`, `narrator:0`, and fixed graphics/simulation keys. | Violates silent headless policy and allows drifting video defaults. |
| All FPS receipts | Single run (`N=1`), no RSS RAM, no cold startup ms, no `p5` percentile, no idle-machine verification, no GPU temp/clock gate. | Insufficient for statistically defensible parity claims. |

### Reference Numbers Currently on Disk (Legacy NeoForge + 4 Perf Mods)

These values are **not** standalone Marrow. They serve as the historical target baseline (Arm D / Arm F) until re-captured under the strict Section 4 protocol.

- **`adais` (RTX 5070 Ti, NeoForge `21.1.250` + 4 perf mods, `rd=12`):**
  - `1920x1080`: slot-0 no-shader avg `1679.54` FPS (med `1838.57`, p1 `485.53`); Complementary Reimagined `910.26` vs Iris `400.75`; Complementary Unbound `892.18` vs `365.40`; BSL `807.20` vs `441.60`; MakeUp Ultra Fast `1212.25` vs `750.87`.
  - `3440x1421` (requested `3440x1440`): slot-0 no-shader avg `2134.89` FPS (med `2221.24`, p1 `679.44`); Complementary Reimagined `473.88` vs Iris `174.20`; Complementary Unbound `463.70` vs `166.90`; BSL `430.84` vs `196.23`; MakeUp Ultra Fast `665.66` vs `271.38`.
- **`air` (Apple M4, NeoForge `21.1.222` + 4 perf mods, `1920x1080`, `rd=12`, raw JSON on `air`):**
  - slot-0 no-shader avg `390.1` FPS; Complementary Reimagined `158.4` vs Iris `57.2`; Complementary Unbound `156.7` vs `42.0`; BSL `127.8` vs `42.7`; MakeUp Ultra Fast `196.4` vs `84.9`.
- **Startup (`tests/bench/receipts/prism_startup.json`):**
  - `Bloodstream 1.21.1` (NeoForge `21.1.250`, 5 active JARs / 11 discovered mod files): **`15,193 ms`** (`modernfix_game_start_ms`), world join `2,678.9 ms`, total `17,871.9 ms`.
  - `Distantly Optimized` (`26.1.2`, Fabric `0.19.3`, 24 active JARs + 2 disabled / 133 Fabric mods): **`24,000 ms`** (`log_span_to_last_startup_atlas_ms`, 1 s log resolution).
  - `IE-Expert-GTNH` (`1.7.10`, Forge-LWJGL3 `10.13.4.1614`, 146 active JARs / 217 FML loaded, `angelica-2.2.36`): **`40,194 ms`** (`fml_bar_loading_ms`, full 146-mod pack).
- **Standalone Marrow microbenchmarks (`tests/bench/receipts/marrow_200mod.json` vs `java_blockentity_10k.json`, valid standalone receipts):**
  - 200-mod cold fuse: `0.631 ms`; `.clot` mmap warm `55.6 us` (cold `5,559 us`); BLAKE3-256 verify `22.1 us`; asset lookup `12.26 ns`.
  - 10,000-node CSR SoA tick: `35.56 us/tick`, `0 B` allocated (5.10x faster than Java `HashMap<Long, BlockEntity>` at `181.44 us/tick` with `180,000,792 B` allocated; 2.25x faster than `direct_ref_oop` at `80.03 us/tick`).
  - Trigram 1,000-recipe index: `1,300.4 us` build, `2,308.9 ns/query`.

> **Action for `site/` (tracked under `BLK-010`):** Keep `rtx5070ti_fps.json` and `m4_air_fps.json` explicitly badged as `NeoForge + 4 perf mods` (never standalone Marrow) until Arms A-F pass and replace them.

---

## 1. Exact Inventory & License Audit

All JARs below were inspected **read-only** via `System.IO.Compression.ZipFile.OpenRead` (bounded stream read, zero execution, all metadata treated as untrusted static data).

### Porting Policy (Two-Tier)

- **DIRECT 1:1 PORT (Permissive):** Verified `MIT`, `BSD`, `Apache-2.0`, `CC0`, or `Unlicense` across both manifest and embedded license files (after auditing nested JARs and nested asset files). Static analysis and direct translation to Blood are approved. Must preserve upstream `LICENSE` text and copyright notice in `mods/<name>/THIRD_PARTY_NOTICES.md` and label as an unofficial Marrow port. Never import non-permissive nested assets or libraries.
- **CLEAN-ROOM ONLY (Non-Permissive):** `PolyForm Shield`, `LGPL-3.0`, `GPL-3.0`, `MPL-2.0` (weak file-level copyleft, outside the `MIT/BSD/Apache-2.0/CC0/Unlicense` allow-list), `tr7zw Protective License`, or `All Rights Reserved`. **Zero upstream code or assets may be copied or translated.** Implement only public, well-known rendering and data-structure algorithms from scratch in Blood.
- **UNVERIFIED:** JAR not present locally; do not classify or port until the upstream JAR/repo SPDX and nested files are inspected.

### 1.1 `Bloodstream 1.21.1` Instance (NeoForge `21.1.250`, MC `1.21.1`, LWJGL `3.3.3`)

Instance path (read-only): `PrismLauncher/instances/Bloodstream 1.21.1/minecraft/mods` (5 active JARs; `bench/all-mods/` also holds `iris-neoforge-1.8.12+mc1.21.1.jar`).

| JAR Filename | Size (B) | SHA-256 (prefix) | Mod ID & Version (from `neoforge.mods.toml`) | Authors | Declared License / Embedded License File | Classification |
|---|---:|---|---|---|---|---|
| `sodium-neoforge-0.6.13+mc1.21.1.jar` | 1,162,994 | `7ACD7AF2EF75EC88` | `sodium` `0.6.13+mc1.21.1` (5 nested JARs) | JellySquid, IMS212 | `Polyform-Shield-1.0.0` (`LICENSE.md`: PolyForm Shield License 1.0.0) | **CLEAN-ROOM ONLY** (source-available non-compete) |
| `ImmediatelyFast-NeoForge-1.6.10+1.21.1.jar` | 368,598 | `9FBB8DCE1BB72FEA` | `immediatelyfast` `1.6.10+1.21.1` (1 nested JAR: `Reflect-1.6.1`) | RK_01 | `LGPL-3.0` (`LICENSE_ImmediatelyFast`: GNU LGPL v3) | **CLEAN-ROOM ONLY** |
| `ferritecore-7.0.3-neoforge.jar` | 121,559 | `D87EA28262715EBF` | `ferritecore` `7.0.3` (0 nested JARs) | malte0811 | `MIT` (no embedded `LICENSE` file inside JAR; fetch verbatim upstream `LICENSE` before porting) | **DIRECT 1:1 PORT** (with attribution) |
| `modernfix-neoforge-5.26.1+mc1.21.1.jar` | 498,852 | `4B0B0F3681325559` | `modernfix` `5.26.1+mc1.21.1` | embeddedt | `GNU LGPL 3.0` (no embedded `LICENSE` file inside JAR) | **CLEAN-ROOM ONLY** |
| `iris-neoforge-1.8.12+mc1.21.1.jar` *(in `bench/all-mods/` only)* | 2,438,548 | `3E3F94D2D5CDCB81` | `iris` `1.8.12-snapshot+mc1.21.1-local` (6 nested JARs) | coderbot, IMS212 | `LGPL-3.0-only` | **CLEAN-ROOM ONLY** (shader comparator only) |
| `bloodstream-neoforge-1.0.0.jar` *(first-party legacy)* | 2,567,702 | `1476572DA1119956` | `bloodstream` `1.0.0` | Bloodstream | `MIT` | First-party legacy prototype (superseded by `mods/bloodstream`) |

### 1.2 `Distantly Optimized` Instance (Fabric `0.19.3`, MC `26.1.2`, LWJGL `3.4.1`)

Instance path (read-only): `PrismLauncher/instances/Distantly Optimized/minecraft/mods` (`Distantly Optimized v7.1 for Fabric 26.1.2`, 24 active JARs + 2 disabled: `indium-1.0.35+mc1.21.jar.disabled`, `modelfix-1.21.3-1.10-fabric.jar.disabled`; JVM: Java 25 `java-runtime-epsilon`, `-XX:+UseZGC`, `-Xms2048M -Xmx8192M`).

Non-performance utility JARs present (not part of the perf audit: `camerautils`, `capes`, `cloth-config`, `fabric-api`, `fabric-language-kotlin`, `fabrishot`, `konkrete`, `melody`, `modmenu`, `voicechat`, `yeetusexperimentus`, `yet_another_config_lib_v3`). All performance and rendering JARs were audited below:

| JAR Filename | Size (B) | SHA-256 (prefix) | Mod ID & Version (from `fabric.mod.json`) | Authors | Declared License / Nested Audit | Classification |
|---|---:|---|---|---|---|---|
| `c2me-fabric-mc26.1.2-0.4.0-alpha.0.4.jar` | 3,775,461 | `6F5CD09738FFCB9B` | `c2me` `0.4.0-alpha.0.4+26.1.2` (29 nested JARs) | RelativityMC, ishland | `MIT` (`LICENSE-MIT.txt`, 2021-2026). All 20 `c2me-*` submods + `mixinsquared` declare `MIT`. 8 third-party libs bundled: `caffeine` (`Apache-2.0`), `rxjava` (`Apache-2.0`), `asyncutil`/`exp4j`/`jctools-core`/`reactive-streams` (no top-level `LICENSE` in JAR), and NightConfig `core-3.6.5`/`toml-3.6.5` (no `LICENSE` in JAR; upstream NightConfig is LGPL-3.0). | **DIRECT 1:1 PORT (`c2me-*` submods only)**; **exclude** all 8 bundled third-party Java libs (use `packages/core/bcfg` for config) |
| `dynamic-fps-3.11.7+minecraft-26.1.0-fabric.jar` | 187,418 | `52EB05524215427A` | `dynamic_fps` `3.11.7` (2 nested JARs) | juliand665, LostLuma | `MIT`; nested `battery-2.1.0.jar` is `MIT` (2024-2026 Lilly Rose Berner). **Nested asset trap:** `dynamic-fps-3.11.7+minecraft-26.1.0-common.jar` contains `assets/dynamic_fps/textures/battery/license.txt` marked **`All Rights Reserved`**. | **DIRECT 1:1 PORT (code only)**; **never** copy `assets/dynamic_fps/textures/battery/*` |
| `ferritecore-9.0.0-fabric.jar` | 72,677 | `213966C72ED967AC` | `ferritecore` `9.0.0` (0 nested JARs) | malte0811 | `MIT` (no embedded `LICENSE` file; fetch upstream `LICENSE` before porting) | **DIRECT 1:1 PORT** (with attribution) |
| `reeses-sodium-options-fabric-2.0.5+mc26.1.1.jar` | 103,481 | `432F60DF294FF2BF` | `reeses-sodium-options` `2.0.5+mc26.1.1` | FlashyReese | `MIT` (`LICENSE.txt`, 2021 FlashyReese) | **DIRECT 1:1 PORT** (UI reference only; optional) |
| `zfastnoise-1.0.34+26.1.2.jar` | 473,438 | `318C1F6771BFCF98` | `zfastnoise` `1.0.34+26.1.2` (2 nested JARs: NightConfig `core-3.8.3`, `toml-3.8.3`) | ZenXArch | **`Mozilla Public License 2.0`** (`LICENSE_zfastnoise`) | **CLEAN-ROOM ONLY** (MPL-2.0 is weak copyleft, **not** MIT/BSD/Apache-2.0/CC0/Unlicense; do not direct-port unless an explicit MPL-2.0 exception is approved) |
| `lithium-fabric-0.24.5+mc26.1.2.jar` | 906,049 | `54A52C4E6A47EE29` | `lithium` `0.24.5+mc26.1.2` | JellySquid, 2No2Name | `LGPL-3.0-only` (`LICENSE.md`: GNU LGPL v3) | **CLEAN-ROOM ONLY** |
| `entityculling-fabric-1.10.2-mc26.1.jar` | 1,582,129 | `0EF04E1E2468128C` | `entityculling` `1.10.2` (2 nested JARs: `TRansition`, `TRender`, both `MIT`) | tr7zw | **`tr7zw Protective License`** (`LICENSE-EntityCulling`, 2021; also includes an `MIT` `LICENSE` from LogisticsCraft 2021) | **CLEAN-ROOM ONLY** |
| `sodium-fabric-0.8.12+mc26.1.2.jar` | 1,844,226 | `E084C5C3C520DC07` | `sodium` `0.8.12+mc26.1.2` (9 nested JARs) | JellySquid | `Polyform-Shield-1.0.0` (`LICENSE.md`: PolyForm Shield License 1.0.0) | **CLEAN-ROOM ONLY** |
| `sodium-extra-fabric-0.8.7+mc26.1.1.jar` | 401,602 | `BA7787879E9154A1` | `sodium-extra` `0.8.7+mc26.1.1` | FlashyReese | `LGPLv3` (`LICENSE.txt`: GNU LGPL v3) | **CLEAN-ROOM ONLY** |
| `iris-fabric-1.10.9+mc26.1.1.jar` | 2,803,860 | `AEA0EEFB174D19AD` | `iris` `1.10.9+mc26.1.1` (5 nested JARs) | coderbot, IMS212, Justsnoopy30, FoundationGames | `LGPL-3.0-only` | **CLEAN-ROOM ONLY** (comparator only) |
| `continuity-3.0.1-beta.2+26.1.jar` | 1,040,001 | `33E8ACB7F264F691` | `continuity` `3.0.1-beta.2+26.1` | PepperCode1 | `LGPL-3.0-only` (`LICENSE_continuity`) | **CLEAN-ROOM ONLY** (Marrow already has `packages/engine/chunk/ctm.blood`) |
| `DistantHorizons-3.0.3-b-26.1.2-fabric-neoforge.jar` | 29,981,704 | `6EF41931843F5426` | `distanthorizons` `3.0.3-b` (45 nested JARs) | James Seibel et al. | `LGPL-3` (`LICENSE.txt` GPL-3 + `LICENSE.LESSER.txt` LGPL-3) | **CLEAN-ROOM ONLY** (out of scope for `rd=12` parity) |

### 1.3 Candidate Perf Mods Not Locally Present (Verified via GitHub API)

Inspected read-only via `gh api repos/<owner>/<repo>/contents` (static text only, never executed; JARs are not in the local PrismLauncher instances yet):

| Mod & Repo | Local Presence | Verified License (`LICENSE` file) | Classification |
|---|---|---|---|
| `BadOptimizations` (`imthosea/BadOptimizations`) | Absent locally | `ISC` (Copyright 2026 Thosea; permissive, MIT-equivalent) | **DIRECT 1:1 PORT (pending allow-list & JAR audit).** Note `ISC` is permissive and functionally equivalent to MIT, though not literally listed in `MIT/BSD/Apache-2.0/CC0/Unlicense`; confirm allow-list entry and inspect release JAR nested files before porting. |
| `MoreCulling` (`FxMorin/MoreCulling`) | Absent locally | **`GPL-3.0`** (GNU General Public License v3) | **CLEAN-ROOM ONLY** (strong copyleft, **not** permissive; do not copy or translate any code). |

### 1.4 `1.7.10` GTNH / Angelica Instance Audit (`IE-Expert-GTNH`)

Inspected read-only from `PrismLauncher/instances/IE-Expert-GTNH/.minecraft/mods` (146 active JARs; Forge-LWJGL3 `10.13.4.1614`, LWJGL `3.4.3`, Java 25 `java-runtime-epsilon`, `-Xms10240M -Xmx10240M -XX:+UseZGC -XX:+UseCompactObjectHeaders`) plus read-only `gh api` license checks:

| JAR Filename / Upstream Repo | Size (B) | SHA-256 (prefix) | Version / Bundled Components | Verified License | Classification |
|---|---:|---|---|---|---|
| `angelica-2.2.36.jar` (`GTNewHorizons/Angelica`) | 12,274,469 | `003748117BC1100B` | `2.2.36` (embeds `celeritas-common 2.6.4-GTNH`, `NotFine`, `glsm`, `hudcaching`, `iris` backport, experimental `sdl-gpu` via SDL3/KosmicKrisp/MoltenVK, `umbra`) | GitHub shows `NOASSERTION` due to relicensing preamble from `Shaders.java`; actual `LICENSE` + `COPYING` + `COPYING.LESSER` is **GNU LGPL v3** | **CLEAN-ROOM ONLY** |
| `Celeritas` (`org.embeddedt.celeritas:celeritas-common`, embedded in Angelica) | *(embedded)* | *(inside Angelica)* | `2.6.4-GTNH` (fork of Embeddium, based on Sodium `0.5.8`) | **`LGPL-3.0`** | **CLEAN-ROOM ONLY** |
| `archaicfix-0.8.0.jar` (`embeddedt/ArchaicFix`) | 293,536 | `15D0DE52361AB200` | `0.8.0` | GitHub shows `NOASSERTION`; repo `COPYING` is **GNU LGPL v3** | **CLEAN-ROOM ONLY** |
| `NotFine` (`jss2a98aj/NotFine`, bundled in Angelica) | *(bundled)* | *(inside Angelica)* | Bundled extra video settings | `LICENSE.txt`: original MCPatcher `MIT`, changes by mist475 **`LGPL-3.0`**, default CTM assets **`CC-BY-SA`** | **CLEAN-ROOM ONLY** (never import CTM assets) |
| `hodgepodge-2.7.219.jar` (`GTNewHorizons/Hodgepodge`) | 1,261,940 | `0BF958115463C984` | `2.7.219` | **`LGPL-3.0`** | **CLEAN-ROOM ONLY** |
| `gtnhlib-0.11.54.jar` (`GTNewHorizons/GTNHLib`) | 1,432,444 | `61340948F200CE52` | `0.11.54` | **`LGPL-3.0`** | **CLEAN-ROOM ONLY** |
| `lwjgl3ify-3.0.39.jar` (`GTNewHorizons/lwjgl3ify`) | 8,267,108 | `C120EF93DFDA5BD5` | `3.0.39` | **`LGPL-3.0`** | **CLEAN-ROOM ONLY** (forbidden in Marrow per `BLK-009`) |
| `bugtorch-1.3.1.jar` (`GTNewHorizons/BugTorch`) | 158,753 | `90F0F47B165EF896` | `1.3.1` | **`MIT`** (Copyright 2020 Jonathan Simmons; fetch verbatim `LICENSE`, none in JAR) | **DIRECT 1:1 PORT** (optional `1.7.10` fixes) |
| `coretweaks-0.3.4.7-GTNH.jar` (`makamys/CoreTweaks`) | 786,937 | `89C117AEEE723DF3` | `0.3.4.7-GTNH` | Repo **`MIT`** (Copyright 2021 makamys); JAR `META-INF/LICENSE` is `Apache-2.0` from bundled dep | **DIRECT 1:1 PORT** (permissive; audit nested files first) |
| `FoamFix-1.7.10-universal-1.0.4.jar` | 312,750 | `3C82A60149F024D9` | `1.0.4` | `LICENSE` **`MIT`** (Vincent Lee / Adrian "asie" Siekierka); also includes `LICENSE.una` | **DIRECT 1:1 PORT** (verify `LICENSE.una` before porting) |

> **Three key corrections caught by direct audit:**
> 1. `zfastnoise-1.0.34+26.1.2.jar` is **`MPL-2.0`** (weak copyleft), not MIT. Marrow already has `packages/game/noise/`, so zero `zfastnoise` code is needed.
> 2. `FxMorin/MoreCulling` is **`GPL-3.0`** (strong copyleft), not MIT. Clean-room only.
> 3. `dynamic-fps` code is `MIT`, but its nested `assets/dynamic_fps/textures/battery/license.txt` is **`All Rights Reserved`**. Code-only port; never copy the battery PNGs.

---

## 2. Exact Gap Analysis vs Existing Marrow Code

Workspace size at `6585ead`: `63` Blood packages (`workspace.blood`), strict `Tier(dep) < Tier(pkg)` DAG, `host/` production Java `2,448` LOC (plus `HostSelfTest.java` `2,235` LOC), `packages/engine/sys/c/` C11 shim `3,514` LOC.

### 2.1 Subsystem Matrix: Built vs Wired

| Subsystem | Files & LOC | Already Built (Verified) | Wired to Vanilla MC? | Key Missing Pieces / Bottlenecks |
|---|---|---|---|---|
| **Chunk Meshing & Culling** (`packages/engine/chunk`, Tier 1) | `section.blood` (690L), `mesher.blood` (640L), `ctm.blood` (92L), `cull.blood` (67L), `tests.blood` (1,424L) | Palette-compressed `ChunkSection` (`bits_per_entry` in `{0,1,2,4,8,16}`); `PaddedSection` (`18x18x18` halo); `BlockRenderInfo`; culled + 2D greedy mesher emitting `@repr(C)` `16 B` `ChunkQuad`; smooth 4-corner AO + diagonal flip; 4-corner block light; 47-tile CTM; zero-alloc `f64`-camera-relative frustum culler (`cull_sections`). | **NO** (`0` references in `runtime`, `sdk`, `mods`, or `host`; `chunk` is not even in `packages/runtime/package.blood` `deps`). | Full-cube axis-aligned quads only (no non-cubic `BakedQuad` path for stairs/slabs/fences/foliage); `light_sky` is a single 4-bit nibble (needs 4-corner smooth sky light); `light_blk` wastes upper 16 bits of `u32`; no biome-blended per-corner tint; no translucent quad sorter; no BFS section occlusion graph; no fog occlusion culling; no animated-sprite visibility tracker. |
| **3D GPU Renderer** (`packages/engine/gpu`, Tier 2) | `lib.blood` (1,698L), `batch3d.blood` (1,515L), `shaders3d.blood` (851L), `icon_atlas.blood` (359L), `tests.blood` (1,570L) | `ChunkRenderer` (`init`, `upload_section`, `draw_section`, `remove_section`), `MeshRenderer`, `BeamRenderer`, `ParticleRenderer`, `GpuPipeline`, `MaterialLut` (256 entries), `BloodUbo` (`std140`), program binary cache. | `GpuPipeline`, `BeamRenderer`, `MeshRenderer`, `ParticleRenderer` are wired for `Bloodstream`/mods. **`ChunkRenderer` is unused** (`0` callers). | 1 VBO + 1 VAO + 1 `glDrawArraysInstanced` **per section** (no shared region arena). `VSH_CHUNK_QUAD` assumes a uniform `uChunkAtlasGrid` (`cols x rows`), not MC's variable-size stitched `blocks.png` atlas. `VSH_CHUNK_QUAD` also discards non-matching layers in the vertex shader (`if (layer != uChunkPass)`) instead of splitting draw ranges by pass. |
| **GL Dispatch & OS Shim** (`packages/engine/sys`, Tier 0) | `gl_dispatch.c` (2,080L), `ipc_win_posix.c` (622L), `dynload.c` (376L), `jni_bridge.c` (277L), `mmap_file.c` (159L), `lib.blood` (702L) | 44 `msys_gl_*` exports; GL 3.3/4.1/4.6 state firewall (`msys_gl_save_state` / `restore_state`); 16-slot read-only `mmap`; 256-slot hot-reload loader with `bmod_thread_enter`/`leave`; PBO RGBA8 readback; GPU timer query. | **YES** (for Bloodstream & Marrow UI/beams). | **Severe hot-path stall:** `msys_gl_draw_chunk_quads` and `ChunkRenderer.upload_section` call `msys_gl_save_state()` / `restore_state()` **per section**, querying `glGetIntegerv` across all `tex_unit_count` (up to `MSYS_GL_TEX_UNITS`, default 16) plus VAO/FBO/program state. **Missing GL calls:** no `glMultiDrawArraysIndirect`, `glMultiDrawElementsBaseVertex`, `glMultiDrawArrays`, `glBufferStorage`, `GL_MAP_PERSISTENT_BIT`, `glMapBufferRange`, `glFenceSync`, or SSBOs; uploads use `glBufferSubData`. **Missing OS calls:** no worker thread pool, mutex/condvar, or process RSS memory query. |
| **2D Instanced UI** (`packages/engine/ui`, Tier 3) | `lib.blood` (2,761L), `compose.blood` (959L), `font.blood` (410L), `shader.blood` (234L) | Single-draw-call `msys_gl_draw_ui_instanced` with packed `40 B` `UiInstance`, 5 Z-layers, 32 clip rects, 3 texture atlases (`uFont`, `uKit`, `uItem`), live semantic UI tree JSON. | **PARTIAL** (Marrow's own HUD/screens on `HOOK_HUD_2D` only). | Not wired to vanilla `GuiGraphics` / `MultiBufferSource.BufferSource` (`1.21.1`) or `GuiRenderer` (`26.1.2`), nor to vanilla text/sign/block-entity/entity batching. Note `ui/lib.blood` still holds `oc-2` tokens; `kits/vanilla` and `engine/theme` handle pixel-art 9-slice rendering. |
| **Pack & Startup** (`packages/core/pack`, Tier 0) | `lib.blood` (2,497L) | `.clot` `mmap` archive, 64-byte-aligned sections `0..15`, BLAKE3-256 verification (`22.1 us`), pre-compiled `SECT_CLASS_PATCHES` (`QUERY_CLASS_PATCH`). | **YES** (for Marrow mods). | Vanilla's `ModelManager` / `ModelBakery` still eagerly loads and bakes every blockstate model at startup; `ResourceLocation` / `Identifier` strings are not interned across reloads. |
| **Frustum & Math** (`packages/core/math`, Tier 0) | `frustum.blood` (65L), `mat.blood` (540L), `vec.blood` (111L) | Gribb-Hartmann `f64`-normalized 6-plane `frustum_from_vp` and `frustum_test_aabb`. | **NO** (not called by `runtime`). | Needs integration with `HostFrame.frustum_planes` (`0x300`) and terrain/entity culling. |
| **Noise & Worldgen** (`packages/game/noise`, `worldgen`, Tier 1-2) | `noise/field.blood` (636L), `density.blood` (597L), `worldgen/pipeline.blood` (1,579L), `chunkbuf.blood` (805L) | `PerlinNoise`, `Simplex2D`, `Worley2D`, `OctaveNoise`, `NormalNoise`, `CubicSpline`, `DensityGraph`, `256 KiB` `ChunkBuf` (`"MCHK"`, `HF_MAIN_CHUNK_BUF_ADDR = 0x0C8`). | **NO** (`0` references to `CHUNK_BUF` in `NativeRuntime.java` or `AdapterRegistry.java`). | `HOOK_CHUNK_NOISE..DECORATE` (`28..31`) exist in `wire`, but `host/` never emits them or maps the `256 KiB` `ChunkBuf` to `ImprovedNoise` / `NoiseChunk`. |
| **Physics & Spatial Index** (`packages/game/ai`, `graph`, Tier 0-1) | `ai/physics.blood` (488L), `graph/spatial.blood` (494L), `graph/csr.blood` (787L) | `ColliderBox`, `move_and_collide`, `step_projectile`, `ChunkSpatialIndex`, zero-alloc CSR graph. | **NO** (used by Blood mods, not vanilla MC `Entity` or `PoiManager`). | Needs minimal `host/` hook and shared off-heap block-collision/POI cache to accelerate vanilla entities and villagers. |
| **Runtime & Wire ABI** (`packages/runtime`, `packages/core/wire`, Tier 6/0) | `runtime/lib.blood` (2,279L), `bridge.blood` (1,227L), `state.blood` (1,815L), `world.blood` (1,153L) | `4,096 B` `HostFrame`, `EventRing`/`CmdRing`/`PacketArena`, 10-function C ABI, `HOOK_*` `0..39` active (`40..63` free = 24 slots), `OUT_*` `0..10`, `CMD_*` `1..25`. | **YES** (for frame/tick/input/content hooks). | Needs `chunk` in `deps`, new hook bits `40..47` for terrain/cull/section-dirty, and a `16-32 MiB` off-heap scratch arena (not the `64 KiB` `CmdRing`) for batched section snapshots and indirect draw commands. |
| **Host Java Agent** (`host/`, Java 25) | `MarrowAgent.java` (341L), `AdapterRegistry.java` (579L), `ContentBridge.java` (658L), `NativeRuntime.java` (211L), 5 others | Java 25 `ClassFile` bytecode transformer with disk class cache (`.marrow/class-cache`); `MarrowBridge` bootstrap shim (`0.3 ns` bitmask gate); `Arena.global()` FFM. Intercepts 30 classes total (`13` `26.1.2` client, `12` `1.21.1` obf, `3` server, `2` conditional `Window`). | **YES** (standalone vanilla only). | `SectionCompiler` (`26.1.2`) is hooked **only** for custom `MarrowProxyBlock` render layers, not terrain replacement. `LevelRenderer` (`gex` on `1.21.1`) is hooked **only** at `renderLevel` return. `AdapterRegistry` uses cached `java.lang.reflect` per frame; perf hooks must use direct `ClassFile` `invokestatic` + `MethodHandle.invokeExact` (zero boxing, zero reflection in section/entity loops). |
| **Profiler & Agent `/bench`** (`packages/core/diag`, `packages/agent/agent`) | `diag/profiler.blood` (429L), `agent/lib.blood` (2,884L) | `RingStats` (`p50_us`, `p95_us`, `p99_us`), `/bench` JSON endpoint, `marrow diff-png` (`--threshold`, `--json`, 5x crimson diff). | **YES**. | `RingStats` caps at **`128` samples** and omits `p1`, `p5`, raw per-frame `ns` dump, and process RSS bytes. `marrow diff-png` lacks `--crop x,y,w,h` needed for Section 5 GUI region checks. |

### 2.2 Critical OpenGL Portability Constraint (`adais` GL 4.6 vs `air` GL 4.1)

Apple's OpenGL-over-Metal driver on `air` stops at **OpenGL 4.1 Core**. It does **not** expose `glMultiDrawArraysIndirect` (GL 4.3), `glBufferStorage` / `GL_MAP_PERSISTENT_BIT` (GL 4.4), or SSBOs (GL 4.3). Every GPU path in `packages/engine/sys/c/gl_dispatch.c` therefore defines **one capability-selected upload/draw pair**:

- **GL 4.4+ / 4.6 Fast Path (`adais`, Linux):** `glBufferStorage` triple-buffered persistent coherent mapped staging ring + `glFenceSync` / `glClientWaitSync` + `glMultiDrawArraysIndirect` (or `glMultiDrawElementsIndirect` with a single static shared quad index buffer) + SSBO for per-section origins and atlas sprite UV rects.
- **GL 4.1 Core Path (`air` macOS):** Orphaned `glMapBufferRange(GL_MAP_WRITE_BIT | GL_MAP_INVALIDATE_BUFFER_BIT | GL_MAP_UNSYNCHRONIZED_BIT)` + `glMultiDrawElementsBaseVertex` (GL 3.2 core) or `glMultiDrawArrays` (GL 3.3 core) + `samplerBuffer` (`GL_TEXTURE_BUFFER`, GL 3.1 core) / UBO for sprite UV rects and per-section origin table (indexed by a 1-byte `region_slot` packed inside the quad/vertex).

### 2.3 Critical Minecraft `1.21.1` vs `26.1.2` Architecture Shifts (Verified via `javap`)

- **Terrain rendering (`26.1.2`):** `LevelRenderer.prepareChunkRenders(Matrix4fc)` returns a `ChunkSectionsToRender` record whose `renderGroup(ChunkSectionLayerGroup, GpuSampler)` submits batched `RenderPass.Draw` calls through `com.mojang.blaze3d.opengl.GlCommandEncoder.executeDrawMultiple(...)`.
- **GUI rendering (`26.1.2`):** `GuiGraphics` was removed and replaced by `GuiGraphicsExtractor` (extracts into `GuiRenderState`) plus `GuiRenderer.render(GpuBufferSlice)` (already batches GUI draws). `perf_batch` therefore delivers a **large** FPS win on `1.21.1` and a **targeted** win on `26.1.2` (font lookup, buffer upload, redundant GL state, block entities).
- **BlockState storage (`26.1.2`):** `StateHolder` **already replaced** `1.21.1`'s Guava `Table<Property, Comparable, S> neighbours` and `Reference2ObjectArrayMap` (`dte.g`, `dte.b`) with flat arrays `Property<?>[] propertyKeys`, `Comparable<?>[] propertyValues`, and `S[][] neighbors`. `perf_memory` therefore saves far more heap on `1.21.1`, while on `26.1.2` it focuses on `BlockBehaviour$BlockStateBase$Cache` deduplication, `VoxelShape` interning, `BakedQuad` vertex-array deduplication, and `Identifier` / model-cache trimming.
- **Models & identifiers (`26.1.2`):** `BlockModelShaper` is replaced by `BlockStateModelSet`; `net.minecraft.resources.ResourceLocation` is removed and replaced by `net.minecraft.resources.Identifier`.

### 2.4 Compact Vertex / Quad Format Decision

Vanilla Minecraft `1.21.1` uses a `32 B/vertex` (`128 B/quad`) terrain vertex format (`POSITION_COLOR_TEX_LIGHTMAP_NORMAL`). Marrow's existing `ChunkQuad` is `16 B/quad` (`4 B/vertex` equivalent before GPU expansion). Extending `ChunkQuad` with 4-corner smooth sky light and a 1-byte `region_slot` (for GL 4.1 multi-draw) fits in **`16 B/quad` (`4 B/vertex`)** by reclaiming the unused 16 upper bits of `light_blk`:

```text
ChunkQuadV2 (16 B/quad = 4 B/vertex, @repr(C), matches instanced expansion or 2x 8 B vertex streams):
  0..3   pos_face: u32     [x:4 | y:4 | z:4 | face:3 | w_m1:4 | h_m1:4 | flip_ao:1 | region_slot:8]
  4..5   tex_id: u16       index into blocks.png sprite UV table (samplerBuffer / SSBO, up to 65,535 sprites)
  6..6   ao_bits: u8       4 x 2-bit corner AO (ao0 | ao1<<2 | ao2<<4 | ao3<<6)
  7..7   flags: u8         [emissive:1 | grass_biome:1 | foliage_biome:1 | water_biome:1 | cull_pad:4]
  8..11  light: u32        [blk0..3: 4x4 bits (0..15) | sky0..3: 4x4 bits (16..31)]
  12..15 tint_rgba: u32    canonical 0xRRGGBBAA (or RGB24 + 8-bit material hint for Bloodstream)
```

For **non-cubic models** (stairs, slabs, fences, torches, foliage, modded `BakedQuad`s), emit a compact **`12 B/vertex`** (`48 B/quad`, 2.67x smaller than vanilla's `128 B/quad`) fixed-point stream (`3x u16` normalized over `[-1, 2]` = `6 B`, `2x u16` UV = `4 B`, `u8` packed light + `u8` color/normal index = `2 B`), or `16 B/vertex` with full RGBA8 + lightmap + normal for exact fidelity when needed; benchmark `12 B` vs `16 B` directly in Phase 2.

### 2.5 Minecraft `1.7.10` Standalone Gate (`BLK-009`) & Engine Differences

Pure vanilla `1.7.10` parity is tracked under **`BLK-009`** in `site/docs/ledgers/BLOCKERS.md`:

- **Why `1.7.10` is currently gated:** Marrow dropped its earlier Forge + `LWJGL3ify` shim because Marrow is 100% standalone (zero Forge, zero Mixin, zero `LWJGL3ify`). `host/bridge` already compiles with `--release 8`, `packages/engine/sys/c/jni_bridge.c` (`277` LOC) already exists, and `minecraft-1.7.10-client.jar` (`5,256,245 B`) is present locally. Closing `BLK-009` requires our own clean-room launcher shim (either a minimal clean-room Java 25 LWJGL2-to-3 surface adapter for unmodified vanilla `1.7.10`, or a Java 8 JNI `marrow-agent-j8.jar` path using `marrow-bridge-core.jar` and `jni_bridge.c`).
- **Rendering differences vs `1.21.1` / `26.1.2`:** Vanilla `1.7.10` targets the OpenGL 1.1-2.1 compatibility profile with immediate-mode `Tessellator` (`bmh`), per-chunk GL display lists inside `WorldRenderer` (`blo`) / `RenderGlobal` (`bma`), heavy fixed-function pipeline (FFP) state churn through `GL11`, no `BakedModel` JSON system (uses `RenderBlocks` + numeric block IDs `0..4095` + 4-bit metadata, world height `y=0..255`), and no HUD batching in `GuiIngame` (`bbv`). Because of this, `perf_terrain` + `perf_batch` yield an even **larger** relative speedup on `1.7.10` than on `1.21.1`.

---

## 3. Ranked 6-Mod Marrow Performance Suite

All 6 mods sit at **Tier 5** under `mods/perf_*` (`caps: []` in `package.blood`, engine caps in `marrow.blood`), compiled into the single `.clot` / fused runtime. Each uses a single `MarrowBridge` static fast-path bitmask (`0.3 ns` skip when disabled).

Every `1.21.1` obfuscated descriptor and `26.1.2` Mojang-mapped descriptor below was verified directly against `PrismLauncher/libraries/com/mojang/minecraft/{1.21.1,26.1.2}/minecraft-*-client.jar` via `javap -s -p` and `client-1.21.1-20240808.144430-mappings.txt`.

### Ranking Summary

| Rank | Mod Package | Inspiration & License Mode | Primary Metric | Expected Impact vs Vanilla *(unmeasured target)* | Est. LOC (Blood + Java + C) | Phase |
|---:|---|---|---|---|---:|---|
| 1 | `mods/perf_terrain` | Sodium-class (**CLEAN-ROOM ONLY**) | FPS, 1% lows, VRAM | **+2.5x to +5.0x FPS** (largest single lever; ~75-85% of FPS gap) | ~4,200 | P1 -> P2 -> P3 |
| 2 | `mods/perf_batch` | ImmediatelyFast-class (**CLEAN-ROOM ONLY**) | FPS (HUD/text/BE/entities) | **+15% to +60% FPS** on `1.21.1` (heavier in bases/UI); **+5% to +15%** on `26.1.2` | ~1,600 | P1 -> P2 |
| 3 | `mods/perf_memory` | FerriteCore (**DIRECT 1:1 PORT**, MIT) | Heap RAM, RSS, GC pauses | **-25% to -45% heap** on `1.21.1`; **-5% to -15%** on `26.1.2` | ~900 | P1 |
| 4 | `mods/perf_startup` | ModernFix-class (**CLEAN-ROOM ONLY**) | Cold startup ms, reload ms | **-20% to -40% cold start** (larger with heavy modpacks) | ~1,400 | P2 -> P3 |
| 5 | `mods/perf_cull` | EntityCulling-class (**CLEAN-ROOM ONLY**) | FPS (caves, farms, villages) | **+5% to +35% FPS** in occluded scenes (small on open vista) | ~1,100 | P2 |
| 6 | `mods/perf_sim` | Lithium-class (**CLEAN-ROOM ONLY**) | MSPT, 1% lows, server tick | **-25% to -45% tick time** in busy worlds (small on idle static frame) | ~2,100 | P3 |

### 3.1 Rank 1: `mods/perf_terrain` (Sodium-Class, Clean-Room Only)

- **Origin:** 100% original Blood implementation of standard voxel engine algorithms (padded section snapshotting, 2D greedy meshing, 6-direction BFS cave/portal visibility graph, regional arena sub-allocation, indirect multi-draw). Zero Sodium code copied (`PolyForm Shield 1.0.0`).
- **Architecture:**
  - Wire `packages/engine/chunk` into `packages/runtime/package.blood`.
  - Hoist `msys_gl_save_state()` / `restore_state()` out of per-section draws to a single begin/end call per terrain render pass (`SOLID`, `CUTOUT_MIPPED`, `CUTOUT`, `TRANSLUCENT`), plus shadow-cached GL bindings.
  - Group `8x4x8` (`256`) chunk sections into one `ChunkRegion` backed by a single power-of-two sub-allocated GPU buffer + VAO (free-list buddy/block allocator in Blood, zero fragmentation).
  - Replace `uChunkAtlasGrid` uniform with a `samplerBuffer` / SSBO sprite UV rect table populated on atlas stitch/reload; compute mip-safe `textureGrad` inside greedy-merged quads (or split greedy quads at animated/non-repeating sprites).
  - Upgrade `ChunkQuad` to `ChunkQuadV2` (`16 B/quad` with 4-corner smooth sky light and `region_slot`) for full cubes, plus `12 B` or `16 B/vertex` non-cubic `BakedQuad` path for stairs, slabs, foliage, fluids, and custom `MarrowProxyBlock` models.
  - Copy dirty `LevelChunkSection` `PalettedContainer` bit-packed `long[]` words + `DataLayer` light nibbles directly into a pinned off-heap `PaddedSection` scratch buffer (via `MemorySegment.copy`, zero `BlockPos` allocation, zero per-voxel JNI crossing).
  - **Threading:** Phase 1 runs meshing on vanilla's existing `SectionRenderDispatcher` worker threads calling a lock-free native `marrow_mesh_section` entrypoint (or `HOOK_SECTION_COMPILE` with thread-local `PaddedSection` + `GreedyScratch`). Phase 2 adds a dedicated C11 worker pool (`packages/engine/sys/c/pool.c`, ~180 LOC) to escape JVM GC safepoints during chunk streaming.
  - **Culling:** Replace vanilla `SectionOcclusionGraph` BFS with a flat-array zero-alloc Blood BFS visibility graph + `math.frustum_test_aabb` + spherical fog occlusion + per-section backface direction bitmask (skip back-facing directional buckets of a section when camera lies on the opposite side).
  - **Draw submission:** GL 4.4+ uses `glBufferStorage` persistent-mapped indirect command buffer + `glMultiDrawArraysIndirect` (1 draw call per visible `ChunkRegion` per pass, ~8-20 calls total at `rd=12`). GL 4.1 (`air`) uses `glMultiDrawElementsBaseVertex` / `glMultiDrawArrays`.
  - **Animated sprites:** Track a bitset of sprite IDs emitted by visible sections; skip `glTexSubImage2D` uploads for off-screen animated sprites.
- **Minimal `host/` `ClassFile` Hook Points:**
  - `1.21.1` (obfuscated):
    - `gex.a(Lgfh;DDDLorg/joml/Matrix4f;Lorg/joml/Matrix4f;)V` (`LevelRenderer.renderSectionLayer`): at head, dispatch to Marrow terrain pass for enabled layers and early-return.
    - `gex.c(Lffy;)V` (`LevelRenderer.compileSections`): at head, drain dirty section queue into off-heap `PaddedSection` ring and upload completed region slices.
    - `gfm.a(ZLffy;Lgie;Ljava/util/List;)V` (`SectionOcclusionGraph.update`): at head, run native Blood BFS + frustum cull and populate visible section list (or bypass when Marrow owns `renderSectionLayer`).
    - `gia$b.a(Z)V` (`RenderSection.setDirty`): at return, push `(sx, sy, sz, immediate)` into dirty ring.
    - `ghz.a(Lkf;Lghx;Lfbq;Lgfk;)Lghz$a;` (`SectionCompiler.compile`): optional fallback hook to extract non-cubic `BakedQuad`s and block-entity lists during Phase 1 before full replacement.
  - `26.1.2` (Mojang-mapped):
    - `net/minecraft/client/renderer/LevelRenderer.prepareChunkRenders(Lorg/joml/Matrix4fc;)Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;`: intercept section-draw list construction and return an empty `ChunkSectionsToRender` when Marrow owns the pass.
    - `net/minecraft/client/renderer/chunk/ChunkSectionsToRender.renderGroup(Lnet/minecraft/client/renderer/chunk/ChunkSectionLayerGroup;Lcom/mojang/blaze3d/textures/GpuSampler;)V`: invoke Marrow pass (`SOLID`/`CUTOUT` or `TRANSLUCENT`) inside the exact framegraph slot so `Bloodstream` and vanilla depth/entities composite cleanly.
    - `net/minecraft/client/renderer/LevelRenderer.compileSections(Lnet/minecraft/client/Camera;)V`: drain dirty sections and flush region uploads.
    - `net/minecraft/client/renderer/SectionOcclusionGraph.update(ZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/culling/Frustum;Ljava/util/List;Lit/unimi/dsi/fastutil/longs/LongOpenHashSet;)V`: native Blood visibility graph update.
    - `net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection.setDirty(Z)V`: push `(sx, sy, sz, immediate)` into dirty ring.
- **Milestones:**
  - **Phase 1:** Hook `setDirty` + `renderSectionLayer`/`renderGroup`; hoist GL state firewall; full-cube `ChunkQuadV2` with `samplerBuffer` atlas UVs + split pass ranges + fallback non-cubic `BakedQuad` bridge; prove `0` crashes on `blood_bench` (`1.21.1` + `26.1.2`) and measure first real FPS jump.
  - **Phase 2:** `8x4x8` `ChunkRegion` sub-allocator, `glMultiDrawArraysIndirect` (GL 4.4+) / `glMultiDrawElementsBaseVertex` (GL 4.1), persistent-mapped staging ring, C11 worker pool, native 6-dir BFS + fog occlusion + directional backface bucketing.
  - **Phase 3:** Smooth biome-blended 4-corner tint, async translucent quad sorting, animated-sprite visibility culling, direct `Bloodstream` G-buffer/shadow pass feed (sharing the exact same `ChunkRegion` indirect buffers with zero second geometry pass).

### 3.2 Rank 2: `mods/perf_batch` (ImmediatelyFast-Class, Clean-Room Only)

- **Origin:** 100% original clean-room implementation (`ImmediatelyFast` is `LGPL-3.0`).
- **Architecture:**
  - Replace immediate per-draw `BufferUploader.drawWithShader` calls in HUD, text, entities, and block entities (`1.21.1`) with a deferred `RenderType`-keyed ring-buffered batcher that flushes once at state/depth-order boundaries.
  - Add a persistent-mapped streaming VBO ring (GL 4.4+) / orphaned `glMapBufferRange` (GL 4.1) for dynamic 2D/entity geometry, avoiding per-draw `glBufferData` reallocations and implicit driver syncs.
  - Cache redundant GL state transitions (active program, VAO, blend, depth mask, bound texture units) inside a lightweight shadow cache in `gl_dispatch.c` and around `GlStateManager` (`1.21.1`).
  - Batch glyph quads in `Font` with a flat ASCII/BMP glyph cache (`u16` lookup table avoiding `HashMap`/codepoint boxing on every character).
  - On `26.1.2`, leave `GuiRenderer`'s built-in batching intact; focus hooks on `GlCommandEncoder.writeToBuffer` streaming ring, `Font.prepareText` glyph fast-path, and `BlockEntityRenderDispatcher` batch grouping.
- **Minimal `host/` `ClassFile` Hook Points:**
  - `1.21.1`:
    - `fhz.e()V` (`GuiGraphics.flush`) and `fhz.a(Ljava/lang/Runnable;)V` (`drawManaged`): enter/exit deferred HUD batch scope.
    - `gez$a.a()V` (`MultiBufferSource$BufferSource.endLastBatch`), `gez$a.b()V` (`endBatch`), `gez$a.getBuffer(Lgfh;)Lfbm;`: coalesce compatible `RenderType` draws while preserving strict painter's-order barriers when a new opaque/translucent overlap or custom shader occurs.
    - `fbe.a(Lfbh;)V` (`BufferUploader.drawWithShader`) and `fbe.d(Lfbh;)Lfbl;` (`upload`): route transient `MeshData` through the streaming ring VBO.
    - `fhx.a(Ljava/lang/String;FFIZLorg/joml/Matrix4f;Lgez;Lfhx$a;II)I` (`Font.drawInBatch`): ASCII glyph lookup fast path.
    - `ggy.a(Ldqh;FLfbi;Lgez;)V` (`BlockEntityRenderDispatcher.render`): batch compatible block entities without per-BE `endBatch()`.
  - `26.1.2`:
    - `net/minecraft/client/gui/Font.prepareText(Ljava/lang/String;FFIZI)Lnet/minecraft/client/gui/Font$PreparedText;`: ASCII/BMP glyph cache fast path.
    - `com/mojang/blaze3d/opengl/GlCommandEncoder.writeToBuffer(Lcom/mojang/blaze3d/buffers/GpuBufferSlice;Ljava/nio/ByteBuffer;)V`: persistent staging ring for transient uploads.
    - `net/minecraft/client/renderer/blockentity/BlockEntityRenderDispatcher.tryExtractRenderState(...)`: keep contiguous state extraction and defer flushes.
- **Milestones:**
  - **Phase 1:** `1.21.1` HUD/text batcher + streaming VBO ring + GL shadow-state cache (`<= 0.000` pixel diff on title screen, F3, and `blood_bench` HUD).
  - **Phase 2:** Entity/block-entity batching (`1.21.1`), `Font.prepareText` + `GlCommandEncoder` staging ring (`26.1.2`), map/font atlas sizing hygiene.

### 3.3 Rank 3: `mods/perf_memory` (FerriteCore Direct 1:1 Port, MIT)

- **Origin:** **DIRECT 1:1 PORT** from `malte0811/FerriteCore` (`MIT`, verified in `ferritecore-7.0.3-neoforge.jar` and `ferritecore-9.0.0-fabric.jar`). Copy upstream `LICENSE` verbatim into `mods/perf_memory/THIRD_PARTY_NOTICES.md` and credit `malte0811`.
- **Architecture:**
  - **`1.21.1` (major win):**
    - Replace per-state Guava `Table<Property, Comparable, S> neighbours` (`dte.g`) with a shared canonical `FastMap<S>` (one flat `S[]` + radix-encoded `PropertyValueTable` shared across all states of a `StateDefinition`), computing `setValue(prop, val)` in `O(1)` integer arithmetic without allocating a `Table` per state.
    - Replace `Reference2ObjectArrayMap` (`dte.b`) with a shared view backed by `FastMap`.
    - Deduplicate `BlockBehaviour$BlockStateBase$Cache` (`dtb$a$a`) instances via structural value hashing (equal `collisionShape`, `occlusionShapes`, `faceSturdy`, `lightBlock`, `isCollisionShapeFullBlock` share one instance).
    - Deduplicate `BakedQuad.vertices` (`int[32]`) arrays via canonical `int[]` interning during model baking (cleared after reload finishes).
    - Deduplicate `MultipartBakedModel` / `Predicate` wrappers and `ModelResourceLocation` strings; deduplicate empty `DataComponentPatch` maps.
    - Compact `SimpleBakedModel` empty side-face lists to a shared `List.of()`.
  - **`26.1.2` (targeted win):**
    - Vanilla `StateHolder` already uses `Property<?>[] propertyKeys`, `Comparable<?>[] propertyValues`, and `S[][] neighbors` (verified via `javap`). Skip `FastMap` neighbor replacement unless profiling shows `neighbors` duplication across `StateDefinition`s; keep `BlockStateBase$Cache` deduplication, `BakedQuad` vertex-array interning, multipart predicate caching, and empty `DataComponentPatch` sharing.
  - Because `StateHolder` objects live on the Java heap, the canonicalization tables are thin `host/` helper classes driven by a native Blood dedup/telemetry tracker in `mods/perf_memory` (reporting bytes saved and collision counts to `/bench`).
- **Minimal `host/` `ClassFile` Hook Points:**
  - `1.21.1`:
    - `dte.a(Ljava/util/Map;)V` (`StateHolder.populateNeighbours`) and `dte.a(Lduf;Ljava/lang/Comparable;)Ljava/lang/Object;` (`StateHolder.setValue`): install and query `FastMap`.
    - `dtb$a.a()V` (`BlockBehaviour$BlockStateBase.initCache`): at return, canonicalize `this.a` (`dtb$a$a`) through the dedup map.
    - `gss.a(Lgss$c;)V` (`ModelBakery.bakeModels`): begin/end reload-scoped `BakedQuad` `int[]` and multipart predicate interning pools, freeing the temporary hash table immediately after `apply`.
  - `26.1.2`:
    - `net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase.initCache()V`: canonicalize `this.cache` at return.
    - `net/minecraft/client/resources/model/ModelManager.reload(...)`: scope temporary `BakedQuad` / `VoxelShape` interning pools to the reload lifecycle and release on completion.
- **Milestones:**
  - **Phase 1:** Complete `FastMap` (`1.21.1`), `BlockStateBase$Cache` dedup (`1.21.1` + `26.1.2`), `BakedQuad` `int[]` dedup, and `DataComponentPatch` empty sharing. Verify heap reduction via `jcmd <pid> GC.heap_info` and OS RSS in `marrow bench-ab`.

### 3.4 Rank 4: `mods/perf_startup` (ModernFix-Class, Clean-Room Only)

- **Origin:** 100% original clean-room implementation (`ModernFix` is `GNU LGPL 3.0`).
- **Architecture:**
  - **Dynamic/lazy model baking (opt-in on vanilla, on-by-default above a configurable state count, e.g. > 5,000 states):** Instead of baking every blockstate variant eagerly at boot, wrap the state-to-model map with a concurrent `SoftReference`/LRU baking cache that bakes models on first `get(state)` call (with a tiny pre-warmed set for common terrain/UI models to avoid first-frame stutter).
  - **`ResourceLocation` / `Identifier` string interning:** Intern `namespace` (and optionally deduplicate `path` via weak bounded interner, cleared on reload) to cut startup `String` churn and heap retention.
  - **Parallel async model & JSON prep:** Keep resource scanning, JSON unbaked-model parsing, and texture-metadata decode across all available CPU workers before the barrier, ensuring zero serial `ModelBakery` stalls.
  - **Class-cache pre-warming:** Persist `MarrowAgent`'s transformed `.class` bytes under `.marrow/class-cache` (already implemented) and pack pre-validated patch hashes into `.clot` `SECT_CLASS_PATCHES` to eliminate cold `ClassFile` re-parsing on warm boots.
- **Minimal `host/` `ClassFile` Hook Points:**
  - `1.21.1`:
    - `gst.a(Laty$a;Laue;Lbnf;Lbnf;Ljava/util/concurrent/Executor;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;` (`ModelManager.reload`) and `gst.a(Lgst$a;Lbnf;)V` (`apply`): install lazy baking wrapper map and release temporary unbaked model ASTs after apply.
    - `gss.a(Lakr;)Lgsy;` (`ModelBakery.getModel`): thread-safe memoized lookup.
    - `akr.a(Ljava/lang/String;Ljava/lang/String;)Lakr;` (`ResourceLocation.fromNamespaceAndPath`): bounded namespace/path interning.
  - `26.1.2`:
    - `net/minecraft/client/resources/model/ModelManager.reload(Lnet/minecraft/server/packs/resources/PreparableReloadListener$SharedState;Ljava/util/concurrent/Executor;Lnet/minecraft/server/packs/resources/PreparableReloadListener$PreparationBarrier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;`: async prep and cache trim.
    - `net/minecraft/client/renderer/block/BlockStateModelSet.get(Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/client/renderer/block/dispatch/BlockStateModel;`: lazy-bake wrapper on cache miss.
    - `net/minecraft/resources/Identifier.fromNamespaceAndPath(Ljava/lang/String;Ljava/lang/String;)Lnet/minecraft/resources/Identifier;`: bounded namespace interning.
- **Milestones:**
  - **Phase 2:** `ResourceLocation`/`Identifier` interning + post-reload AST release + `.clot` class-patch verification.
  - **Phase 3:** Lazy `BakedModel` / `BlockStateModel` baking cache with configurable threshold and bounded first-frame pre-warm (must add `<= 0.5 ms` worst-case first-frame spike on `blood_bench`).

### 3.5 Rank 5: `mods/perf_cull` (EntityCulling-Class, Clean-Room Only)

- **Origin:** 100% original clean-room implementation (`EntityCulling` is `tr7zw Protective License`).
- **Architecture:**
  - Implement classic **Amanatides & Woo (1987) 3D DDA voxel traversal** in pure Blood (`@budget(max_heap_allocs: 0)`), querying a flat 1-bit-per-voxel opaque-full-cube occupancy bitset (`512 B` per `16x16x16` section = `~2.5 MiB` for an entire `rd=12` world of ~5,000 sections!) updated incrementally whenever `perf_terrain` snapshots a dirty section.
  - Each frame, `host/` writes a compact off-heap array of candidate entity and block-entity AABBs (`32 B` each: `id: u32`, `flags: u32`, `min_x/y/z: f32`, `max_x/y/z: f32`, up to `4,096` entries = `128 KiB`).
  - A background C11 worker thread (or Phase-1 inline pass capped at `150 us`) casts rays from camera position to the 8 corners of each expanded AABB (plus 1 center ray; early-exit visible on first unoccluded hit; conservative bypass if camera is inside the AABB, distance `< 4` blocks, entity is glowing/nametagged/player, or section occupancy bit is unloaded).
  - Double-buffer the resulting visibility bitset (`512 B` for `4,096` entities); `shouldRender` reads one bit with zero allocation and zero lock (`MemorySegment.get(JAVA_LONG_UNALIGNED, ...)`).
  - Reuse the exact same occupancy bitset for block entities (with an allow-list for beacon beams and oversized renderers like `LaserIO` nodes).
- **Minimal `host/` `ClassFile` Hook Points:**
  - `1.21.1`:
    - `gkh.a(Lbsr;Lgie;DDD)Z` (`EntityRenderDispatcher.shouldRender`): at head, check 1-bit visibility result for `entity.getId()`; return `false` when occluded.
    - `ggy.a(Ldqh;FLfbi;Lgez;)V` (`BlockEntityRenderDispatcher.render`): at head, check 1-bit visibility result for the block entity's packed index; return early when occluded.
  - `26.1.2`:
    - `net/minecraft/client/renderer/entity/EntityRenderDispatcher.shouldRender(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDD)Z`: 1-bit visibility early return.
    - `net/minecraft/client/renderer/blockentity/BlockEntityRenderDispatcher.tryExtractRenderState(Lnet/minecraft/world/level/block/entity/BlockEntity;FLnet/minecraft/client/renderer/feature/ModelFeatureRenderer$CrumblingOverlay;)Lnet/minecraft/client/renderer/blockentity/state/BlockEntityRenderState;`: return `null` when occluded (skipping both extraction and submission).
- **Milestones:**
  - **Phase 2:** `512 B/section` occupancy bitset + Amanatides-Woo 3D DDA in Blood + async double-buffered visibility bitset + zero false-cull verification on `blood_bench` and a closed-wall entity test arena (MAE `<= 0.000` for visible entities, `0` beacon/player pops).

### 3.6 Rank 6: `mods/perf_sim` (Lithium-Class, Clean-Room Only)

- **Origin:** 100% original clean-room implementation (`Lithium` is `LGPL-3.0-only`).
- **Architecture:**
  - **Fast AABB / voxel collision:** Reuse `packages/game/ai/physics.blood` (`ColliderBox`) for axis-aligned sweep when colliding solely against full cubes and slabs (the 99% case), bypassing `VoxelShape` `ArrayList` allocation and `BlockCollisions` `AbstractIterator` virtual dispatch; fall back to vanilla `VoxelShape` only for complex multi-box shapes.
  - **POI spatial hash:** Replace Java `Stream<PoiRecord>` allocations and `Optional` boxing in `PoiManager` queries (`getInChunk`, `getInSquare`, `getInRange`) with a chunk-bucketed flat index backed by `packages/game/graph/spatial.blood` (`ChunkSpatialIndex`), iterating sections in concentric ring order.
  - **Random block-tick skipping:** Cache a per-`LevelChunkSection` `randomTickableCount` (and compact bitset of ticking-block coordinates); skip empty/non-ticking sections immediately inside `ServerLevel.tickChunk` without invoking `PalettedContainer.get()` on 3 random coordinates.
  - **AI sensor & goal caching:** Cache shared nearest-player / POI sensor queries within the same server tick using generation stamps, avoiding redundant radius scans across mobs in the same chunk.
- **Minimal `host/` `ClassFile` Hook Points:**
  - `1.21.1`:
    - `bsr.a(Lbsr;Lexc;Lewx;Ldcw;Ljava/util/List;)Lexc;` (`Entity.collideBoundingBox`) and `dcg.e(Lbsr;Lewx;)Ljava/lang/Iterable;` (`CollisionGetter.getBlockCollisions`): fast-path when all touched states are full-cube or air.
    - `ces.b(Ljava/util/function/Predicate;Ljd;ILces$b;)Ljava/util/stream/Stream;` (`PoiManager.getInSquare`) and `ces.c(...)` (`getInRange`): concentric spatial-hash iterator.
    - `aqu.a(Ldvi;I)V` (`ServerLevel.tickChunk`): fast random-tick loop over non-empty ticking sections.
  - `26.1.2`:
    - `net/minecraft/world/entity/Entity.collideBoundingBox(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/AABB;Lnet/minecraft/world/level/Level;Ljava/util/List;)Lnet/minecraft/world/phys/Vec3;`.
    - `net/minecraft/world/level/CollisionGetter.getBlockCollisions(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;)Ljava/lang/Iterable;`.
    - `net/minecraft/world/entity/ai/village/poi/PoiManager.getInSquare(...)` and `getInRange(...)`.
    - `net/minecraft/server/level/ServerLevel.tickChunk(Lnet/minecraft/world/level/chunk/LevelChunk;I)V`.
- **Milestones:**
  - **Phase 3:** Fast full-cube collision + `tickChunk` skipping + POI spatial hash. Verify exact vanilla parity on a deterministic headless seed (`0x6D6172726F77`) with 1,000 ticks and 200 entities (identical final positions and tick checksums, matching the `java_blockentity_10k` rigor).

### 3.7 Verified-MIT Companion Mods (Follow-On, Phase 3+)

Two additional locally verified `MIT` mods cover workloads outside static `rd=12` rendering:

| Mod Package | Upstream Source & License | Scope & Notes |
|---|---|---|
| `mods/perf_worldgen` | `C2ME` `0.4.0-alpha.0.4+26.1.2` (`c2me-*` submods only, **DIRECT 1:1 PORT**, `MIT`; **exclude** all 8 bundled third-party Java libs) + existing `packages/game/noise/` & `packages/game/worldgen/` | Parallel chunk-gen scheduling, chunk I/O serialization, and density-function/noise evaluation (`ImprovedNoise`: `eof.a` on `1.21.1`, `ImprovedNoise.noise` on `26.1.2`; `NoiseChunk`). Wire `256 KiB` `ChunkBuf` (`HF_MAIN_CHUNK_BUF_ADDR = 0x0C8`) to `HOOK_CHUNK_NOISE..DECORATE` (`28..31`). Not needed to match static `blood_bench` FPS, critical for chunk-streaming parity vs `Distantly Optimized`. |
| `mods/perf_idle` | `Dynamic FPS` `3.11.7` (**DIRECT 1:1 PORT, code only**, `MIT`; **exclude** `assets/dynamic_fps/textures/battery/*` marked `All Rights Reserved`) | Throttle frame rate when unfocused, minimized, or hovered (`fgo.bh()I` on `1.21.1`, `Minecraft.getFramerateLimitTracker()` on `26.1.2`). **Must be explicitly disabled during all benchmark runs** (`-Dmarrow.perf.idle=false`) so unattended/background captures never throttle! |

### 3.8 Angelica (`1.7.10`) & Iris Shader Techniques (Clean-Room Integration Map)

Both `GTNewHorizons/Angelica` (with embedded `Celeritas 2.6.4-GTNH`, `NotFine`, `ArchaicFix`) and `IrisShaders/Iris` are **`LGPL-3.0`** (zero code copied). Below is how every high-impact public technique they use maps cleanly into Marrow's original Blood architecture across all three versions:

#### A. Angelica / Celeritas Top FPS Techniques (Clean-Room)

| Technique | Why It Wins | Target Marrow Package | Applies To | Clean-Room Design in Marrow |
|---|---|---|---|---|
| **`GLStateManager` full state elision (+ FFP-to-core GLSL)** | `1.7.10` calls `GL11.glEnable/Disable/glBindTexture/glColor/glBlendFunc/glMatrix*` thousands of times per frame; driver validation dominates CPU time. | `gl_dispatch.c` + `mods/perf_batch` + `host/` (`1.7.10`) | `1.7.10` (massive), `1.21.1` (medium) | Maintain a flat struct shadow cache of active GL caps, blend, depth, cull, active texture unit, bound textures, matrices, and program in C11 / Java; drop no-op transitions before calling OpenGL. On `1.7.10`, translate FFP state into a compact UBO + generated GL 3.3 core uber-shader so `1.7.10` also runs on macOS GL 4.1 Core (which has no compatibility profile). |
| **7-facing-bucket quad culling** | Roughly 45-55% of axis-aligned terrain quads in visible sections face strictly away from the camera. | `packages/engine/chunk` + `mods/perf_terrain` | `1.7.10`, `1.21.1`, `26.1.2` | Partition every compiled section's quads into **7 contiguous buckets**: `DOWN (-Y)`, `UP (+Y)`, `NORTH (-Z)`, `SOUTH (+Z)`, `WEST (-X)`, `EAST (+X)`, and `UNASSIGNED` (slanted/non-axis/custom). At draw time, compute a 6-bit mask from `cam_pos` vs section AABB min/max (e.g. skip `EAST` when `cam_x < sx*16`); emit indirect draw commands only for non-empty visible buckets (always include `UNASSIGNED`). |
| **`HUDCaching` dirty offscreen FBO at 20 Hz** | Vanilla HUD (`GuiIngame` / `Gui`) re-tesselates hearts, armor, hotbar, XP bar, bossbar, and F3 text every single frame at 1,000+ FPS. | `mods/perf_batch` + `packages/engine/gpu` | `1.7.10` (huge), `1.21.1` (large with F3) | Render HUD into a dedicated RGBA8 offscreen FBO only when a dirty flag triggers or `>= 50 ms` elapsed (`20 Hz` default, configurable). On cached frames, blit the FBO in **1 fullscreen textured quad**. Invalidate immediately on health, food, air, XP, hotbar slot, inventory, chat, bossbar, scoreboard, or F3-text change. Render crosshair on top uncached (or invalidate on view-target change) for zero-latency aiming. **Note:** match `hudCachingActive` (`false` vs `true`) identically in Arm J vs Arm K. |
| **Off-heap `DirectTessellator` & `FontRenderer` batching** | `1.7.10` `Tessellator` (`bmh`) stages vertices in a heap `int[]`, copies to a `ByteBuffer`, and flushes every small draw; `FontRenderer` (`bbu`) emits 1 quad per glyph with redundant color/texture state. | `mods/perf_batch` | `1.7.10` | Back `bmh` with a direct off-heap `ByteBuffer` / `MemorySegment` streaming ring; write packed vertices directly, batch adjacent `drawString` (`bbu`) glyph quads with an ASCII width/UV lookup table, and coalesce adjacent calls sharing texture + GL state. |
| **Celeritas region arenas + translucent index-only re-sorting** | Re-meshing a whole section just to sort water/glass quads when the player walks causes severe frame-time spikes; per-section VBOs thrash the driver. | `mods/perf_terrain` | `1.7.10`, `1.21.1`, `26.1.2` | Pack `8x4x8` sections into one region GPU buffer with a free-list sub-allocator. For `TRANSLUCENT`, upload vertex/quad data **once** alongside a compact CPU-side quad-centroid array (`6 B/quad`). When camera section or view angle crosses a threshold, re-sort only a compact `u16`/`u32` **index buffer** on a worker thread and stream it via the staging ring (zero re-meshing, zero vertex re-upload). |
| **Parallel atlas decode, batched upload & mipmaps** | Serial PNG decode + per-sprite `glTexSubImage2D` stalls `1.7.10` startup and resource reload. | `mods/perf_startup` | `1.7.10` | Decode PNGs across worker threads into one staged RGBA8 atlas buffer, generate mipmaps in parallel, and upload each mip level in a single `glTexImage2D` call inside `TextureMap` (`bpz`). |
| **`EntityCulling` + TESR static caching** | Hundreds of chests, signs, skulls, and beacons inside bases issue separate immediate-mode GL calls every frame even behind walls or unchanged. | `mods/perf_cull` + `mods/perf_batch` | `1.7.10`, `1.21.1`, `26.1.2` | Run async Amanatides-Woo 3D DDA occlusion culling against the `512 B/section` occupancy bitset on `RenderManager` (`bnn`) and `TileEntityRendererDispatcher` (`bmk`). Batch/instance static chest/sign/skull/beacon geometry and apply configurable item-entity render distance culling. |
| **ArchaicFix / NotFine-class micro-wins** | Redundant light updates, fluid neighbor re-checks, and unconditional animated-texture uploads burn `1.7.10` CPU. | `mods/perf_terrain` + `mods/perf_sim` | `1.7.10` | Skip animating off-screen atlas sprites, cache fluid neighbor lookups during meshing, optimize `World.updateLightByType` with a flat BFS ring (zero `BlockPos`/boxed allocs), and expose clean toggle options (fast/fancy leaves, clouds, rain, fog, VBO clouds) in Marrow config. |

#### B. Iris's Best Shader Optimizations (Clean-Room, for `mods/bloodstream` + `perf_terrain`)

| Optimization | Clean-Room Design in `mods/bloodstream` & `perf_terrain` | Target Payoff |
|---|---|---|
| **Shadow-caster frustum culling & texel-snapped ortho box** | Intersect the camera view frustum with the `shadowDistance` sphere, compute the tightest light-space AABB, and snap min/max bounds to exact shadow-map texel increments (zero shadow-edge shimmer on camera rotation). Cull chunk sections, entities, and tile entities outside this frustum before submission; cap tile-entity shadow casters at `shadowTileEntityMaxDistance` (default `32` blocks) and skip tile entities already baked into terrain meshes. | Cuts shadow-pass draw calls and vertex count by 50-75%. |
| **Packed G-buffer layout** | Pack albedo in `RGBA8`, normals in **octahedral-encoded** `RG16F` / `RGB10_A2` (instead of `RGBA16F`), block+sky lightmap in `RG8`, and `material_id` + `entity_id` + PBR flags in one `RGBA8UI` target (4 compact targets instead of 8+). | Cuts framebuffer memory bandwidth ~40-50% at `3440x1440` (`adais`) and on Apple M4 (`air`). |
| **Depth-only minimal shadow shader & shared region buffers** | Submit shadow geometry directly from the **same** `ChunkRegion` indirect buffers with a minimal depth-only vertex shader (decodes position only; skips AO, tint, normal, and lightmap). Run a null fragment shader on `SOLID`; enable alpha-test only on `CUTOUT`. | Eliminates fragment cost on opaque shadow casters and avoids duplicate VBO uploads. |
| **Dirty-region shadow-map caching** | Track sun-angle delta, camera-cell delta, and whether any chunk section inside the shadow frustum became dirty. When all three are unchanged (and no moving shadow-casting entity entered), reuse the previous frame's shadow map directly (applies to third-party multi-pass shaderpacks compiled via `packages/core/glsl` and `PassGraphRuntime`; `Bloodstream`'s built-in presets are `Off` plus `30` post-process grading presets without a shadow-map pass). | Eliminates shadow pass on static/slow frames without stale shadows on block edits. |
| **Single-pass instanced entity/BE material ID tagging** | Store `entity_id` / `block_entity_id` inside the per-instance `MeshInstance` buffer (`packages/engine/gpu/batch3d.blood`) instead of issuing a `glUniform1i` + separate draw call per entity type. | Keeps entity/block-entity shader passes batched at high entity counts. |

#### C. Verified `1.7.10` Notch-Obfuscated `host/` Hook Points (Vanilla `minecraft-1.7.10-client.jar`)

Verified directly via `javap -p` against unmodified `minecraft-1.7.10-client.jar` (active once `BLK-009` standalone launcher lands):

| Vanilla `1.7.10` Class (MCP Name) | Obfuscated Class & Key Methods | Hook Purpose |
|---|---|---|
| `Minecraft` | `bao` (lifecycle / loop / tick) | Init, shutdown, frame begin/end, client tick, `splash_done`. |
| `RenderGlobal` | `bma.a(Lsv;ID)I` (`sortAndRender`), `bma.a(Lsv;Z)Z` (`updateRenderers`), `bma.a(Lsv;Lbmv;F)V` (`renderEntities`) | Replace display-list terrain rendering with `perf_terrain` `ChunkRegion` multi-draw + drain dirty sections. |
| `WorldRenderer` | `blo.a(Lsv;)V` (`updateRenderer`), `blo.f()V` (`markDirty`) | Push dirty `16x16x16` section coordinates into off-heap snapshot ring; bypass GL display-list compilation. |
| `Tessellator` | `bmh` (`a()I` `draw`, `b()V` `startDrawingQuads`, `a(I)V` `startDrawing`, `a(DDDDD)V` `addVertexWithUV`) | Route into off-heap `DirectTessellator` streaming ring + GL state elision. |
| `FontRenderer` | `bbu.a(Ljava/lang/String;IIIZ)I` (`drawString`) | Batched ASCII/BMP glyph quad emitter with lookup table. |
| `GuiIngame` | `bbv.a(FZII)V` (`renderGameOverlay`) | `HUDCaching` dirty offscreen FBO (20 Hz default, immediate invalidation on HUD state change). |
| `EntityRenderer` | `blt.a(FJ)V` (`renderWorld`), `blt.b(F)V` (`updateCameraAndRender`) | World-post (`Bloodstream`) and HUD hook ordering. |
| `RenderManager` | `bnn.a(Lsa;DDDFFZ)Z` (`renderEntity`) | 1-bit `perf_cull` DDA occlusion skip + entity batching. |
| `TileEntityRendererDispatcher` | `bmk.a(Laor;DDDF)V` (`renderTileEntityAt`) | 1-bit `perf_cull` occlusion skip + static TESR cache/batching. |
| `TextureMap` | `bpz.b(Lbqy;)V` (`loadTextureAtlas`), `bpz.d()V` (`updateAnimations`) | Parallel PNG decode, batched single-call atlas upload, and visible-only sprite animation. |

### 3.9 Shared `host/` & `wire` Infrastructure Changes (Done Once in Phase 1)

| Component | Exact Change | LOC Est. |
|---|---|---:|
| `packages/core/wire/lib.blood` + `HostAbi.java` | Reserve `HOOK_SECTION_DIRTY = 1 << 40`, `HOOK_TERRAIN_COMPILE = 1 << 41`, `HOOK_TERRAIN_CULL = 1 << 42`, `HOOK_TERRAIN_DRAW = 1 << 43`, `HOOK_CULL_SUBMIT = 1 << 44`, `HOOK_MODEL_RELOAD = 1 << 45`, `HOOK_IDLE_CAP = 1 << 46`. Add `HF_PERF_ARENA_ADDR` (`0x0D8`, `u64`, `32 MiB` off-heap scratch arena) and `HF_PERF_ARENA_BYTES` (`0x0E0`, `u64`). Bump nothing in `ABI_VERSION = 1` (pure additive extension of reserved slots). | ~120 |
| `packages/runtime/package.blood` | Add `Dep { name: "chunk", caps: [] }` and wire `mods/perf_*` (plus gate via `marrow.perf` config / `.clot` mod enable flags so Arm B vs Arm C run the exact same binary). | ~60 |
| `packages/engine/sys/c/gl_dispatch.c` | Add `msys_gl_begin_pass` / `msys_gl_end_pass` (single save/restore), shadow state cache, `glMultiDrawArraysIndirect` (GL 4.3+), `glMultiDrawElementsBaseVertex` (GL 3.2+), `glBufferStorage` / `glMapBufferRange` / `glFenceSync`, and `GL_TEXTURE_BUFFER` (`samplerBuffer`). | ~480 |
| `packages/engine/sys/c/pool.c` (Phase 2) | Minimal C11 worker thread pool (`pthread` on POSIX, `CreateThread` on Windows) + SPSC/MPMC ring + `msys_process_rss_bytes()` (`GetProcessMemoryInfo` / `mach_task_basic_info` / `/proc/self/statm`). | ~220 |
| `packages/core/diag/profiler.blood` + `packages/agent/agent/lib.blood` | Add an opt-in flat `Vec<u64>` per-frame `ns` capture buffer (capacity `4,096` frames) controlled by `/bench/start` and `/bench/stop` returning raw `ns` samples, `p1`, `p5`, `p50`, `p95`, `p99`, `avg_fps`, `median_fps`, `p1_low_fps`, `rss_bytes`, `native_active`, and `draw_calls`. | ~240 |
| `cli/cmd_diff_docs.blood` | Add `--crop x,y,w,h` (and bounds validation) to `marrow diff-png` for Section 5 GUI/HUD region checks. | ~90 |
| `host/legacy17/` (`BLK-009`) | Clean-room standalone `1.7.10` launcher (zero Forge, zero `LWJGL3ify`): either Java 25 LWJGL2-to-3 surface adapter or Java 8 JNI launcher reusing `marrow-bridge-core.jar` (`--release 8`) + `jni_bridge.c` (`277` LOC), plus `GLStateManager` shadow cache & FFP-to-GL3.3 shim. | ~1,400 |

---

## 4. Strict A/B Benchmark Protocol & Honesty Contract

### 4.1 Hard Honesty Rules

1. **Same world, same camera, same time, same render distance:**
   - World: fresh read-only copy of `<repo>\bench\mc-run\saves\blood_bench` staged into an isolated temporary `--gameDir` **before every single run** (so entity movement, chunk writes, or GC history never bleed between runs; never mutate `bench/mc-run` or PrismLauncher).
   - Camera: `x=16.5, y=84.0, z=-95.5, yaw=-88.0, pitch=5.0`.
   - World time: `world_time_ticks=4500` (daytime, `doDaylightCycle=false`, `doWeatherCycle=false`, clear weather).
   - Render distance: `rd=12`, simulation distance: `12` (explicitly pinned).
   - HUD/hand: `hideHud=true`, `hideHand=true` (for world FPS arms; a separate `hud_on` sub-case measures `perf_batch` with `F3` + HUD visible).
2. **Same JVM, heap, and audio across paired arms:**
   - `1.21.1` arms (A-F): **Microsoft OpenJDK `25.0.1+8-LTS`** (`java-runtime-epsilon`) for standalone Marrow and unmodified vanilla, **OR** document a side-by-side JVM match using `25.0.1` for NeoForge if NeoForge `21.1.250` boots cleanly on Java 25; if NeoForge `21.1.250` requires Java 21, run Arm A on both Java 21 (`java-runtime-delta`, `21.0.7+6-LTS`) and Java 25 so the JVM delta is isolated rather than hidden!
   - Heap & GC: **`-Xms4G -Xmx4G -XX:+UseG1GC`** (fixed heap eliminates resize jitter during measurement; matches across A-F. For `26.1.2` Arms G-H, use **Java `25.0.1+8-LTS`**, `-Xms4G -Xmx4G -XX:+UseZGC` to match `Distantly Optimized`'s own `instance.cfg` `JvmArgs=-XX:+UseZGC`, plus an optional G1GC cross-check).
   - Audio (mandatory silent headless): `ALSOFT_DRIVERS=null` in process environment, plus `soundCategory_master:0.0`, `tutorialStep:none`, `narrator:0` in `options.txt`.
3. **True framebuffer resolution (no silent clamping):**
   - `adais` (Windows 11, RTX 5070 Ti): **`1920x1080`** and **`3440x1440`**. Launch **borderless fullscreen** (or `fullscreen:true` at `3440x1440`) and **abort the run** if `gl_width != requested_width || gl_height != requested_height` (eliminates the `3440x1421` Windows titlebar clamp).
   - `air` (macOS 27, Apple M4, fanless): **`1920x1080`** (and optional native `2560x1664` noted separately). Enforce a **cool-idle gate** (`>= 180 s` cooldown between runs and macOS thermal pressure `Nominal`) because `air` is fanless.
4. **Idle-machine pre-flight gate:**
   - Abort or wait before each run if host CPU utilization `> 10%` (5 s average), GPU utilization `> 5%` (on `adais`), or another `java`/`blood`/`minecraft` process is running.
   - Optional idle-process filtering (`--ignore-zero-cpu-daemons` for `bun`/`node`/`deno`, or repeatable case-insensitive `--ignore-idle-process <name>`) is strictly opt-in; default `--strict` behavior is unchanged when neither flag is set. Matching processes are skipped only when verified per-process CPU is `<= 0.5%` (fail-closed on unknown, non-finite, or malformed readings). Compilers, linkers, build tools, JVMs, `minecraft`, `blood`, and `marrow` are hard-blocked and can never be ignored. Every skipped process is recorded in `ignored_processes`.
   - Disable `perf_idle` / `Dynamic FPS` (`-Dmarrow.perf.idle=false`) and set `pauseOnLostFocus:false`.
5. **Exact JVM/flag alignment with `bench/launch_win.ps1` and `bench/bench_adais.ps1`:**

| Parameter | Prior `bench_adais.ps1` / `launch_win.ps1` | New `marrow bench-ab` Protocol | Why Changed |
|---|---|---|---|
| Heap | `-Xms2G -Xmx8G` (default GC) | `-Xms4G -Xmx4G -XX:+UseG1GC` (`-XX:+UseZGC` on G/H) | Prevents mid-run heap expansion jitter; explicit GC. |
| Warmup frames | `30` (BS 3440), `25` (Iris & BS 1080) | **`120` frames** (identical on every arm, after chunk-load settle!) | Lets C2 JIT and GPU driver shader caches settle evenly. |
| Chunk settle | Implicit | Wait until `compiled_queue == 0` and `0` dirty sections for `60` consecutive frames (timeout `30 s`). | Eliminates in-flight chunk-mesh bias between arms. |
| Measured frames | `100` (BS 3440), `80` (Iris & BS 1080) | **`300` frames** (identical on every arm) | Needed for stable `p1` (3 worst frames vs 0.8 frames) and `p5`. |
| Trials per cell | `1` | **`3` independent cold-process runs** (interleaved order `A,B,C,D,E,F` x 3) | Eliminates thermal/cache drift; reports median of 3 runs + spread. |
| Screenshots | `true` in `sanity`, `false` in `adais-bench` | **`false`** during timing window; 1 verification PNG taken **after** the 300-frame timer stops (in the same run) to prove identical rendered frame. | Zero readback cost inside the timed window, plus visual proof. |
| Iris harness isolation | `bloodstream-neoforge-1.0.0.jar` loaded inside Iris arm | **Remove** `bloodstream` from Arm D & Arm F. Use a tiny standalone camera/timer instrumentation JAR (`bench-probe.jar`, ~80 LOC, zero rendering/mixin hooks) or NeoForge/Fabric CLI auto-join + external timing. | Zero Bloodstream code inside competitor arms. |
| Native audio | Unset | `ALSOFT_DRIVERS=null` | Enforces silent runs. |
| `options.txt` keys | 5 keys | **20 pinned keys** (see Section 6.2) | Prevents drifting AO, clouds, mipmaps, biome blend, or FOV. |
| `native_active` | `false` on `adais` | Must be **`true`** for Arms B, C, E, G, J (recorded per run; `false` marks run invalid). | Ensures real native `marrow.dll` / `libmarrow.dylib` execution. |
| `maxFps` | `260` (MC sentinel for Unlimited) | `260` + `enableVsync:false` + `fullscreen:false` (borderless at exact res) or `fullscreen:true` | Unthrottled; verify via driver G-Sync/V-Sync off. |

6. **Required metrics recorded per trial (and median across 3 trials):**
   - `avg_fps`, `median_fps` (`1e9 / p50_ns`)
   - `p1_low_fps` (`1e9 / p99_ns`, i.e. worst 1% frame time), `p5_low_fps` (`1e9 / p95_ns`), `p95_low_fps` (`1e9 / p5_ns`)
   - `min_ms`, `p1_ms`, `p5_ms`, `p50_ms`, `p95_ms`, `p99_ms` (raw frame-time distribution, exact nearest-rank on sorted `300` frame deltas; `min_ms` is derived from `frame_deltas_ns` rounded to 4 decimals, emitting a warning and keeping the computed value if a probe-reported `min_ms` differs, while receipt validation rejects negative finite values and accepts absent or `null`)
   - `rss_mb_peak` and `rss_mb_steady` (OS working set / resident set size at end of timed window)
   - `cold_startup_ms` (process spawn `t0` to `splash_done` / title screen first rendered frame)
   - `world_join_ms` (world-open trigger to first world frame with `chunk_settle == true`)
   - `draw_calls_per_frame` (where reported by Marrow `/bench` or GL probe; `null` for uninstrumented vanilla)
   - `verify_png_sha256` and `verify_mae_vs_arm_a` (for no-shader arms B, C, D)

### 4.2 Benchmark Matrix (Arms A-F on `1.21.1`, G-H on `26.1.2`, I-K on `1.7.10`)

#### Primary Matrix: Minecraft `1.21.1` (`blood_bench`, `rd=12`, camera `16.5, 84.0, -95.5, yaw=-88, pitch=5`, `time=4500`)

| Arm | Stack | Shaders | Purpose |
|---|---|---|---|
| **A** | Unmodified vanilla `1.21.1` (+ `bench-probe.jar` timer only) | None | True zero-mod vanilla floor |
| **B** | Standalone Marrow `1.21.1` (0 perf mods, `native_active=true`) | None | Proves Marrow loader overhead vs Arm A (target: within `<= 2%` of Arm A) |
| **C** | Standalone Marrow `1.21.1` + Marrow perf suite (`perf_terrain`, `perf_batch`, `perf_memory`, `perf_startup`, `perf_cull`, `perf_sim`) | None | Standalone Marrow no-shader headline (target: `>= 0.95x` Arm D median FPS, `<= 1.05x` RSS, `<= 0.75x` cold startup) |
| **D** | NeoForge `21.1.250` + `Sodium 0.6.13` + `ImmediatelyFast 1.6.10` + `FerriteCore 7.0.3` + `ModernFix 5.26.1` (no Bloodstream, no Iris) | None | Competitor 4-mod baseline |
| **E** | Standalone Marrow `1.21.1` + Marrow perf suite + `mods/bloodstream` (`native_active=true`) | `Complementary Reimagined`, `BSL`, `MakeUp Ultra Fast` | Standalone Marrow shaded headline (target: `>= 1.5x` Arm F median FPS across all 3 packs) |
| **F** | NeoForge `21.1.250` + 4 perf mods + `Iris 1.8.12` (no Bloodstream!) | `ComplementaryReimagined_r5.7.1.zip`, `BSL_v10.1.1.zip`, `MakeUp-UltraFast-9.4c.zip` | Competitor shaded baseline |

#### Secondary Matrix: Minecraft `26.1.2` (`rd=12`, identical camera/world migrated once into a read-only `blood_bench_26_1_2` copy)

| Arm | Stack | Shaders | Purpose |
|---|---|---|---|
| **G** | Standalone Marrow `26.1.2` + Marrow perf suite (no shaders; optional `+ Bloodstream` sub-arm `G-shaded`) | None (and optional 3 packs) | Standalone `26.1.2` baseline |
| **H** | Fabric `0.19.3` + `Distantly Optimized` perf subset (`Sodium 0.8.12`, `FerriteCore 9.0.0`, `Lithium 0.24.5`, `EntityCulling 1.10.2`, `C2ME 0.4.0-alpha.0.4`, `Sodium Extra 0.8.7`, `ZFastNoise 1.0.34`, `fabric-api`; **excluding** `Distant Horizons`, `Dynamic FPS`, `voicechat`, `continuity` so `rd=12` matches cleanly; optional `+ Iris 1.10.9` sub-arm `H-shaded`) | None (and optional 3 packs) | Competitor `26.1.2` baseline |

#### Tertiary Matrix: Minecraft `1.7.10` (`rd=12`, dedicated `blood_bench_1_7_10` world, gated on `BLK-009`)

> **World compatibility note:** `1.21.1` Anvil worlds (paletted string block IDs, `y=-64..319`) cannot be opened in `1.7.10` (numeric IDs, `y=0..255`). Arms I, J, and K all run on a single frozen, read-only `blood_bench_1_7_10` save (seed `120265299357559` / `0x6D6172726F77`, overworld forest/hills/water vista, pinned camera, `time=4500`, `rd=12`). Match `HUDCaching` identically across J and K (primary: `hudCachingActive=false`, matching `IE-Expert-GTNH`'s own `angelica-modules.cfg`; secondary `-hud20` sub-arm: `hudCachingActive=true, hudCachingFPS=20` with HUD visible).

| Arm | Stack | Shaders | Purpose |
|---|---|---|---|
| **I** | Unmodified vanilla `1.7.10` (+ minimal Java 8 `bench-probe.jar` timer only, zero Forge) | None | True zero-mod `1.7.10` display-list floor |
| **J** | Standalone Marrow `1.7.10` + Marrow perf suite (gated on `BLK-009`; zero Forge, zero `LWJGL3ify`; sub-arms: `J-bare`, `J-hud20`, `J-shaded`) | None (and optional `Complementary Reimagined` / `BSL` on `J-shaded`) | Standalone Marrow `1.7.10` headline (target: `>= 0.95x` Arm K median FPS, `<= 0.5x` cold startup) |
| **K** | GTNH `Angelica 2.2.36` minimal perf stack (Forge `10.13.4.1614` + `LWJGL3ify 3.0.39` + `UniMixins 0.3.1` + `GTNHLib 0.11.54` + `Angelica 2.2.36` [embedded `Celeritas 2.6.4-GTNH` + `NotFine`] + `ArchaicFix 0.8.0` + `Hodgepodge 2.7.219`; sub-arms: `K-hud20`, `K-shaded` with `enableIris=true`) | None (and optional same packs on `K-shaded`) | Competitor `1.7.10` `Angelica` baseline (exact JARs from `IE-Expert-GTNH`, without the other 139 content mods so terrain matches 1:1) |

*(An optional separate **`K-pack`** reference tracks full `IE-Expert-GTNH` 146-mod startup/FPS, currently `40,194 ms` startup in `prism_startup.json`, and is never mixed into the clean Arm I/J/K table.)*

#### Optional Diagnostic Ablation (Phase 1-3 Engineering Runs)

Run `C1..C6` cumulatively (`B + perf_terrain`, `+ perf_batch`, `+ perf_memory`, `+ perf_startup`, `+ perf_cull`, `+ perf_sim`) plus a `hud_on` variant (`F3` overlay + hotbar visible) and a `chunk_stream` variant (linear flythrough across 32 new chunks) to quantify every individual mod's real contribution.

### 4.3 Results Table Template (Pending Hardware Execution)

> Every cell below is `pending` (`null` in JSON). Do **not** fill from prior `NeoForge + 4 perf mods` runs or from estimates.

| Host & Resolution | Arm | Median FPS | p1 Low FPS | p5 Low FPS | p95 Low FPS | p50 ms | p95 ms | Steady RSS (MB) | Cold Start (ms) | Status |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| `adais` `1920x1080` | A (Vanilla `1.21.1`) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `1920x1080` | B (Marrow `1.21.1` bare) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `1920x1080` | C (Marrow `1.21.1` + perf) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `1920x1080` | D (NeoForge + 4 perf) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `1920x1080` | E (Marrow + perf + BS, 3 packs) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `1920x1080` | F (NeoForge + 4 perf + Iris, 3 packs) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `3440x1440` | A (Vanilla `1.21.1`) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `3440x1440` | B (Marrow `1.21.1` bare) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `3440x1440` | C (Marrow `1.21.1` + perf) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `3440x1440` | D (NeoForge + 4 perf) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `3440x1440` | E (Marrow + perf + BS, 3 packs) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `3440x1440` | F (NeoForge + 4 perf + Iris, 3 packs) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `air` `1920x1080` | A-F (`1.21.1`, cool-idle) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `1920x1080` | G (Marrow `26.1.2` + perf) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `1920x1080` | H (Fabric `26.1.2` + DO subset) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `3440x1440` | G / H (`26.1.2`) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `air` `1920x1080` | G / H (`26.1.2`, cool-idle) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `1920x1080` | I (Vanilla `1.7.10`) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `1920x1080` | J (Marrow `1.7.10` + perf) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending (`BLK-009`) |
| `adais` `1920x1080` | K (GTNH `Angelica 2.2.36`) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending |
| `adais` `3440x1440` | I / J / K (`1.7.10`) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending (`BLK-009` for J) |
| `air` `1920x1080` | I / J / K (`1.7.10`, cool-idle) | `null` | `null` | `null` | `null` | `null` | `null` | `null` | `null` | pending (`BLK-009` for J) |

---

## 5. `1:1` Pixel-Perfect Mod Port E2E Diff Contract

Performance parity means nothing if our ported content mods look visually different from upstream. Every one of the 5 ported mods (`LaserIO`, `Ender IO`, `Refined Storage`, `Mekanism`, and `JEI`) must pass an automated pixel-diff suite comparing **standalone Marrow on unmodified vanilla** against an **isolated upstream NeoForge/Fabric reference instance** (read-only comparator only; never bundled into Marrow).

### 5.1 Pass/Fail Thresholds (`marrow diff-png`)

`marrow diff-png` computes normalized RGBA8 MAE on the `[0, 1]` scale (`mae = sum(|a - b|) / (w * h * 4 * 255)`, where `0.002` = `0.2%` `mae_pct`).

| Capture Region | Required Normalized MAE | Equivalent `mae_pct` | Max Changed Pixels (advisory) | Notes |
|---|---:|---:|---:|---|
| **Full frame** (`1280x720` or `1920x1080`, 3D scene or scene + open GUI) | **`<= 0.002`** | `<= 0.2%` | `<= 1.0%` | Allows tiny 1-LSB rounding on MSAA-off smooth-lighting / depth interpolation; fails immediately on wrong tint, flipped UV, missing face, or wrong model. |
| **Cropped GUI / HUD region** (machine panel, terminal, card menu, JEI sidebar, tooltip, slot grid) | **`0.000` to `0.001`** | `0.0%` to `0.1%` | `<= 0.2%` | Enforces exact `GL_NEAREST` integer-pixel alignment, 9-slice bevels, recessed slots, progress arrows, energy bars, fluid gauges, and crisp drop-shadowed font glyphs. `0.000` (bit-exact) is the goal for static 2D textures. |
| **Performance renderer parity** (Arm C vs Arm A, Arm B vs Arm A, no shaders) | **`<= 0.001`** | `<= 0.1%` | `<= 0.5%` | Proves `perf_terrain`, `perf_batch`, and `perf_cull` introduce zero missing quads, AO flips, mipmap seams, or false entity culls. |

Whenever any threshold fails, `marrow diff-png --out-diff <name>_diff5x.png --always-diff` generates a 5x crimson diff PNG that must be inspected before claiming a pass.

### 5.2 Deterministic Capture Environment (Mandatory for Both Sides)

- Fixed resolution `1280x720`, `guiScale:3` (integer scale, zero fractional DPI), `fov:70.0`, `enableVsync:false`, `renderDistance:8`, `mipmapLevels:0` for strict `0.000` 2D/UI comparisons (plus a separate `mipmapLevels:4` 3D pass), `ao:true`, `smoothLighting:true`, `renderClouds:"false"` (`clouds:false` on `1.7.10`), `graphicsMode:1` (Fancy), `particles:2` (Minimal), `bobView:false`, `entityShadows:false`.
- Identical deterministic superflat showcase arena (`marrow arena-init`, seed `0x6D6172726F77`), daylight locked at `time=6000` (noon), clear weather, `doMobSpawning=false`, `randomTickSpeed=0`.
- Exact same camera pose `(x, y, z, yaw, pitch)` and cursor coordinates `(mx, my)` (for hover-tooltip shots) with cursor hidden or pinned at `(0, 0)` for non-hover shots.
- Fixed animation tick (`frame_index` or frozen world tick `t=100`) so animated textures (lava, furnace flames, glowing energy bars, rotating JEI items) sample the exact same sprite frame on both instances.
- Identical upstream font/resource pack (`Mojangles` + imported verified-permissive upstream mod assets in `.clot`).

### 5.3 Per-Mod Visual Parity Matrix (All 5 Ported Mods)

> **Current wiring note:** At `6585ead`, `mods/laserio` is linked in `packages/runtime/package.blood`. `mods/enderio`, `mods/refinedstorage`, `mods/mekanism`, and `mods/jei` compile in `workspace.blood` and must be wired into `runtime` + `.clot` content registration before running their live diff suites.

| Mod | Upstream Reference Instance (Isolated, Read-Only) | Required Shot Categories | 3D Models & Blockstates | GUIs & HUDs (Cropped `<= 0.001`) | Fonts & Item Icons |
|---|---|---|---|---|---|
| **LaserIO** | Vanilla MC `1.21.1` + NeoForge + upstream `LaserIO` (`MIT`) | 8 shots | Laser Node (all 6 faces), Laser Connector, Laser Connector Advanced, node with 1-6 installed cards, depth-occluded colored laser beams (item/fluid/energy/redstone) + beam crossing solid wall | Node 6-face GUI, Item Card (Extract/Insert/Stock/Sensor, filter/overclocker slots), Fluid/Energy/Redstone Card, Card Cloner, Filter Basic/Count/Tag/Mod/NBT | Exact slot count text (`64`), tab labels, channel/priority numbers, all card/filter/wrench item icons |
| **Ender IO** | Vanilla MC `1.21.1` + NeoForge + upstream `Ender IO` (`CC0-1.0` / `Unlicense` code; verify nested assets) | 12 shots | Alloy Smelter (`lit=false/true`, `facing=N/S/E/W`), SAG Mill, Stirling Generator, Slice'N'Splice, Soul Binder, Capacitor Bank multiblock (`1x1`, `2x2`), Conduit Bundle (item+fluid+energy+redstone+ME with facade & 6-way connections), Obelisks | Alloy Smelter (mode button, dual energy/progress bars, IO side-config overlay), SAG Mill (grinding ball bar), Conduit probe/filter GUI, Travel Anchor, Enchanter, Dimensional Transceiver | `uI` / `FE` readout strings, tooltip rarity colors, capacitor/conduit/dark-steel/gear item icons |
| **Refined Storage** | Vanilla MC `1.21.1` + NeoForge + upstream `Refined Storage` (`MIT`) | 10 shots | Controller (`active`/`inactive`/`nearly_off`, dyed variants), Grid / Crafting Grid / Pattern Grid / Fluid Grid, Disk Drive (`0/4/8` disks with green/orange/red/blue LEDs), Cable + Importer/Exporter/External Storage/Constructor/Destructor, Crafter, Wireless Transmitter | Crafting Grid (9x4 + 3x3 + search bar + sort/view/size/redstone side buttons), Fluid Grid (millibucket suffix `1.5B` / `500mB`), Disk Drive (8 slots + fullness bar), Autocrafting preview tree, Crafter Manager | Compact stack counts (`1.2K`, `10M`), search cursor & match highlight, storage disk/part/processor/upgrade icons |
| **Mekanism** | Vanilla MC `1.21.1` + NeoForge + upstream `Mekanism` (`MIT`) | 14 shots | Enrichment Chamber, Metallurgic Infuser, Crusher, Osmium Compressor, Chemical Infuser, Digital Miner (`3x3x3` bounding box + overlays), Universal Cable / Mechanical Pipe / Pressurized Tube / Logistical Transporter (all 4 tiers), Thermal Evaporation / Dynamic Tank / Fission Reactor / Industrial Turbine / SPS multiblocks | Metallurgic Infuser (infuse-type bar + energy bar + side-config color-coded 6-face map + upgrades tab + transporter tab + redstone/security tabs), Chemical Crystallizer, Digital Miner filter GUI, QIO Dashboard, Formulaic Assemblicator | `FE`/`J`/`mB` chemical formula subscripts/labels, tier-colored names (Basic/Advanced/Elite/Ultimate), MekaSuit/Meka-Tool/ore-processing dust/clump/shard/crystal icons |
| **JEI** | Vanilla MC `1.21.1` + NeoForge + upstream `JEI` (`MIT`) | 8 shots | N/A (2D overlay + 3D isometric item-icon bakes rendered into `GuiItemAtlas` / `icon_atlas`) | Right-hand ingredient overlay (page counter `1/42`, `<` `>` buttons, search box with `@mod` `#tag` `$tag` `&id` `^color`), left-hand bookmarks panel, Crafting `3x3` recipe view, Smelting/Blasting view, multi-category tab strip, `+` recipe-transfer ghost/red-highlight overlay, ingredient tooltip with mod name in italic blue | Italic blue mod-name line, exact Mojangles glyph advance & shadow, search filter highlighting, crisp 3D isometric block icons matching vanilla lighting angles (note `BLK-011`: replace ASCII-only fallback with full glyph support so `U+00B7` and arrows never render as `?`) |

### 5.4 CLI Verification Flow (`marrow diff-png`)

Once `cli/cmd_diff_docs.blood` gains `--crop x,y,w,h`:

```text
# Full-frame gate (<= 0.002 normalized MAE = 0.2%)
marrow diff-png ref_laserio_node.png marrow_laserio_node.png \
  --threshold 0.002 --out-diff diff_laserio_node_5x.png --always-diff --json

# Cropped GUI gate (<= 0.001 normalized MAE = 0.1%; target 0.000)
marrow diff-png ref_laserio_gui.png marrow_laserio_gui.png \
  --crop 376,128,528,498 --threshold 0.001 \
  --out-diff diff_laserio_gui_crop_5x.png --always-diff --json
```

---

## 6. Blood-First A/B Benchmark Runner Plan & Scaffold (`marrow bench-ab`)

Per the repository's **Blood-first & single CLI** rule (and `BLK-006`), the A/B runner belongs inside the native `marrow` CLI (`cli/cmd_bench_ab.blood`), reusing `packages/agent/launcher` (PrismLauncher metadata/library/natives resolver), `packages/core/image` (PNG verification), and `packages/agent/agent` (HTTP driver for Marrow arms). No new JS/Bun scripts are added outside `site/`.

*(Note: This specification owns only `site/docs/specs/PERF_PARITY_PLAN.md`. The scaffold below is the exact contract for the follow-up implementation commit that creates `cli/cmd_bench_ab.blood`.)*

### 6.1 CLI Interface

```text
marrow bench-ab \
  --run \
  --arms A,B,C,D,E,F,G,H,I,J,K \
  --res 1920x1080,3440x1440 \
  --rd 12 \
  --runs 3 \
  --warmup 120 \
  --frames 300 \
  --clot-arm-b dist/bare.clot \
  --hide-hud \
  --hide-hand \
  --ignore-zero-cpu-daemons \
  --ignore-idle-process ffmpeg \
  --world bench/mc-run/saves/blood_bench \
  --heap-mb 4096 \
  --interleave \
  --out tests/bench/receipts/ab_1_21_1_adais.json \
  --json
```

Key flags implemented in `cli/cmd_bench_ab.blood` (also accepted on `--dry-run` / `--check-idle` as noted):

- `--clot-arm-b <path>` (`--run`, `--dry-run`): optional bare `.clot` pack override applied only to Arm B (for example, a pack built with `marrow fuse --no-vessel-patches`). Relative paths passed to `--clot` and `--clot-arm-b` are resolved to absolute paths once before pre-flight and Java launch. Marrow arms record their active `.clot` SHA-256 digest under `mods_sha256["marrow.clot"]`.
- `--hide-hud` and `--hide-hand` (`--run`, `--dry-run`): opt-in flags (default `false` on CLI parse; `--init-receipt` seeds them to `true`) that pass `-Dbench.probe.hideHud=true` and `-Dbench.probe.hideHand=true` to `bench-probe.jar` and record `protocol.hide_hud` and `protocol.hide_hand` in the receipt.
- `--ignore-zero-cpu-daemons` (`--check-idle`, `--run`): opt-in shortcut that ignores only `bun`, `node`, and `deno` when their verified per-process CPU is `<= 0.5%`.
- `--ignore-idle-process <name>` (`--check-idle`, `--run`): repeatable, case-insensitive process-name filter (for example, `ffmpeg`) that ignores a matching process only when its verified per-process CPU is `<= 0.5%`. Fails closed on unknown (`< 0%`), non-finite, or malformed CPU values (queried via `ps -eo pid=,pcpu=,comm=` on POSIX and a bounded two-sample `Get-Process` CPU delta on Windows only when filtering is opted in). Hard-blocks compilers, linkers, build tools, JVMs (`java`, `javaw`, `javac`), `minecraft`, `blood`, and `marrow` in both CLI parsing and the conflict partitioner. Default `--strict` behavior is unchanged when neither flag is set. Ignored processes are recorded transparently in `ignored_processes` (idle-check JSON, human output, and `protocol.ignored_processes` in receipts).
- `--resume <partial.json>` (`--run`): resumes an interrupted partial checkpoint after checking receipt schema, machine, `--runs`, `--rd`, `--display-scale`, `--allow-clouds`, `protocol.hide_hud`, `protocol.hide_hand`, scheduled arms/cells, and (whenever Arm B has retained `ok` trials) the Arm B `.clot` SHA-256 digest under `mods_sha256["marrow.clot"]`. Also carries forward `protocol.ignored_processes`.

### 6.2 Canonical `options.txt` (Written Fresh to Every Isolated `--gameDir`)

```properties
version:3955
enableVsync:false
maxFps:260
fullscreen:false
overrideWidth:1920
overrideHeight:1080
renderDistance:12
simulationDistance:12
entityDistanceScaling:1.0
guiScale:2
fov:0.0
graphicsMode:1
ao:true
renderClouds:"false"
particles:0
mipmapLevels:4
biomeBlendRadius:2
entityShadows:true
pauseOnLostFocus:false
soundCategory_master:0.0
tutorialStep:none
narrator:0
```

*(Clouds default to off: `renderClouds:"false"` on `1.21.1`/`26.1.2`, `clouds:false` on `1.7.10`; pass `--allow-clouds` to enable. Resume an interrupted partial checkpoint with `marrow bench-ab --run ... --resume <partial.json>`, which verifies matching `hide_hud`, `hide_hand`, and Arm B's `mods_sha256["marrow.clot"]` SHA-256 digest before reusing retained trials. For `3440x1440` on Windows, pass `fullscreen:true` or borderless window flag and verify actual `gl_width == 3440 && gl_height == 1440`. For `26.1.2` Arms G-H, write `26.1.2`'s matching `version` data version and set `--gc zgc`.)*

### 6.3 Pure-Blood Execution Flow (`cli/cmd_bench_ab.blood`)

1. **Pre-flight & hardware probe:**
   - Capture OS, CPU, logical core count, GPU vendor/renderer/driver (via GL info or `nvidia-smi` / `system_profiler`), Java version (`java -version`), `blood` version, git HEAD SHA, and dirty status.
   - Resolve any relative `--clot` and `--clot-arm-b` paths to absolute paths once, then verify read-only inputs exist: `--world` directory, PrismLauncher vanilla JAR & assets, `marrow.dll`/`libmarrow.dylib`, `marrow-agent-core.jar`, `pack.clot` (plus any `--clot-arm-b` override), and (for Arms D/F/H) exact SHA-256 of every staged competitor JAR against Section 1's table.
   - Reject if any competitor JAR hash does not match or if `--out` would overwrite without `--force`.
2. **Build interleaved trial schedule:**
   - For `trial` in `0..runs`, for each `(res, arm, pack)` in `(resolutions x arms x shader_packs)`: enqueue one independent cold-process `TrialSpec`.
   - Interleaving (`A0, B0, C0, D0, E0, F0, A1, ...`) prevents systematic drift from OS background tasks or thermal warming.
3. **Idle-machine check (before every trial):**
   - Sample CPU busy % over `5 s` (abort/retry if `> 10%`).
   - On Windows with NVIDIA GPU, sample `nvidia-smi --query-gpu=utilization.gpu,temperature.gpu,clocks.gr` (wait if `util > 5%`).
   - On macOS (`air`), parse `pmset -g therm` line-by-line (so a `"no thermal warning level has been recorded"` note does not mask later warnings or `CPU_Speed_Limit` lines), confirm thermal pressure is `Nominal`, and enforce `180 s` cooldown since previous trial ended.
   - Confirm zero conflicting processes are running (unless explicitly exempted via `--ignore-zero-cpu-daemons` or `--ignore-idle-process <name>` with verified CPU `<= 0.5%`; hard-blocked compilers, linkers, build tools, JVMs, `minecraft`, `blood`, and `marrow` are never ignored, and skipped processes are recorded in `ignored_processes`).
4. **Stage isolated temp `--gameDir`:**
   - Create `<temp>/marrow-ab/<run_id>/<trial_tag>/`.
   - Copy `--world` into `saves/blood_bench/` (read-only source never touched).
   - Write canonical `options.txt` and `servers.dat` (empty).
   - Stage only the exact JARs/configs belonging to `arm`:
     - **Arm A:** vanilla classpath + `-javaagent:bench-probe.jar` (no Marrow, no NeoForge, no perf mods).
     - **Arm B:** vanilla classpath + `-javaagent:marrow-agent-core.jar -Dmarrow.perf.enabled=false -Dmarrow.agent=true` (pass `--clot-arm-b <path>` to supply a separate bare `.clot` pack; its SHA-256 is stored in `mods_sha256["marrow.clot"]`).
     - **Arm C:** vanilla classpath + `-javaagent:marrow-agent-core.jar -Dmarrow.perf.enabled=true -Dmarrow.perf.idle=false -Dmarrow.agent=true`.
     - **Arm D:** NeoForge `21.1.250` + 4 perf JARs + `bench-probe.jar` (explicitly assert `bloodstream*.jar` and `iris*.jar` are **absent**).
     - **Arm E:** Arm C + `mods/bloodstream` enabled with selected preset.
     - **Arm F:** Arm D + `iris-neoforge-1.8.12+mc1.21.1.jar` + selected shader `.zip` in `shaderpacks/` (explicitly assert `bloodstream*.jar` is **absent**).
     - **Arm G / H:** same pattern on `26.1.2` with Java 25 and `-XX:+UseZGC`.
     - **Arm I / J / K (`1.7.10`):** stage `blood_bench_1_7_10`; Arm I runs unmodified vanilla `1.7.10` + Java 8 `bench-probe.jar`; Arm J runs standalone Marrow `1.7.10` (`BLK-009`, zero Forge/LWJGL3ify); Arm K runs the exact 7-JAR GTNH `Angelica 2.2.36` minimal perf subset with `hudCachingActive` matched to Arm J (assert `IE-Expert-GTNH`'s other 139 content mods are absent).
5. **Launch, settle, time, sample RSS, capture 1 post-window PNG:**
   - Set env `ALSOFT_DRIVERS=null`, record monotonic `t_spawn_ns`.
   - Wait for `splash_done` marker -> record `cold_startup_ms`.
   - Auto-join `blood_bench`, teleport to `16.5, 84.0, -95.5, yaw=-88.0, pitch=5.0`, lock time `4500`, clear weather, hide HUD/hand.
   - Wait for chunk settle (`0` dirty/compiling sections for `60` consecutive frames) -> record `world_join_ms`.
   - Assert actual GL viewport `== requested res` (abort trial as `invalid_resolution` on mismatch).
   - Run `120` warmup frames.
   - Start timer (`/bench/start` or `bench-probe.jar` trigger); collect `300` consecutive raw `frame_ns` deltas (plus `rss_bytes` peak & steady via `msys_process_rss_bytes()` / OS query).
   - Stop timer; assert `native_active == true` on Arms B, C, E, G.
   - **After** stopping timer, capture 1 verification PNG (`verify.png`), compute SHA-256, and run `marrow diff-png` vs Arm A's `verify.png` (for no-shader arms B, C, D).
   - Request clean quit (`/act quit` or `bench-probe` quit); wait for exit code `0` (kill tree on timeout `240 s`).
   - Delete temp `saves/` copy after archiving `verify.png`, `run.log`, and raw `frame_ns` JSON.
6. **Aggregate & emit `marrow.ab_receipt/1`:**
   - Compute exact nearest-rank percentiles plus `min_ms` (derived from `frame_deltas_ns` rounded to 4 decimals, warning if a probe-reported `min_ms` differs; receipt validation rejects negative finite values while keeping absent and `null` valid) on each trial's `300` sorted `frame_ns` values, then select the median trial (by `median_fps`) plus per-metric `min`/`median`/`max` across all 3 trials.
   - Emit both JSON (`--out`) and a deterministic Markdown summary table.

### 6.4 Receipt Schema (`marrow.ab_receipt/1`)

```json
{
  "schema_version": "marrow.ab_receipt/1",
  "generated_at": "2026-12-22T00:00:00Z",
  "repo_head": "6585ead",
  "repo_dirty": false,
  "protocol": {
    "world": "blood_bench",
    "camera": [16.5, 84.0, -95.5, -88.0, 5.0],
    "world_time_ticks": 4500,
    "render_distance": 12,
    "simulation_distance": 12,
    "warmup_frames": 120,
    "measured_frames": 300,
    "runs_per_cell": 3,
    "interleaved": true,
    "audio_driver": "null",
    "hide_hud": true,
    "hide_hand": true,
    "heap_mb": 4096,
    "gc": "g1"
  },
  "host": {
    "machine": "adais",
    "os": "Windows 11 x86_64",
    "gpu": "NVIDIA GeForce RTX 5070 Ti",
    "gl_version": "4.6.0 NVIDIA 617.42",
    "java_version": "25.0.1+8-LTS"
  },
  "arms": [
    {
      "arm": "C",
      "mc_version": "1.21.1",
      "loader": "marrow-standalone",
      "shader_pack": null,
      "requested_res": "1920x1080",
      "actual_gl_res": "1920x1080",
      "mods_sha256": {},
      "median": {
        "avg_fps": null,
        "median_fps": null,
        "p1_low_fps": null,
        "p5_low_fps": null,
        "p95_low_fps": null,
        "min_ms": null,
        "p1_ms": null,
        "p5_ms": null,
        "p50_ms": null,
        "p95_ms": null,
        "p99_ms": null,
        "rss_mb_steady": null,
        "rss_mb_peak": null,
        "cold_startup_ms": null,
        "world_join_ms": null,
        "native_active": null,
        "verify_mae_vs_arm_a": null
      },
      "trials": []
    }
  ]
}
```

*(When opt-in idle-process filtering skips at least one process, `protocol.ignored_processes` lists each skipped non-empty process label and is omitted when empty. Marrow arms store their active `.clot` SHA-256 under `mods_sha256["marrow.clot"]`. Each trial record and `median` object includes `min_ms` rounded to 4 decimals, or `null` when pending.)*

### 6.5 Note on `bench-probe.jar` (Minimal Competitor-Arm Timer)

Arms A, D, F, and H do not load Marrow, so they need a tiny (~80 LOC), MIT-licensed, read-only instrumentation agent (`host/probe/BenchProbe.java`, compiled with `--release 21` and `--release 25`) containing **zero** Marrow runtime hooks, zero rendering changes, and zero mixins. It only:

1. Prints `[BenchProbe] splash_done` once the title screen is rendered.
2. Joins `blood_bench`, applies camera `(16.5, 84.0, -95.5, -88.0, 5.0)`, `time=4500`, clear weather, and hides HUD/hand.
3. Records `System.nanoTime()` at swap-buffers across `300` frames after chunk settle + `120` warmup frames, reads `gl_width`/`gl_height` once, takes 1 `glReadPixels` PNG after the timer stops, writes `trial.json`, and exits `0`.

*(Verify that Arm A with `bench-probe.jar` vs Arm A without it differs by `< 0.5%` using external OS presentmon/driver timing before finalizing the receipt.)*

---

## 7. Phased Delivery Roadmap & Exit Criteria

| Phase | Deliverables | Exit Criteria |
|---|---|---|
| **Phase 1: Foundation + Honest Baseline** | 1. Shared `wire` hooks (`40..46`), `HF_PERF_ARENA_ADDR`, `gl_dispatch.c` pass-scoped save/restore + shadow cache.<br>2. `perf_terrain` v1 (full-cube `ChunkQuadV2`, `samplerBuffer` atlas UVs, split pass ranges, non-cubic fallback).<br>3. `perf_batch` v1 (`1.21.1` HUD/text batcher + streaming VBO ring).<br>4. `perf_memory` (FerriteCore MIT direct port: `FastMap` on `1.21.1`, `BlockStateBase$Cache` + `BakedQuad` dedup on both).<br>5. `marrow bench-ab` + `bench-probe.jar` + `marrow diff-png --crop`.<br>6. First real Arm A-H capture on `adais` (and `air` cool-idle). | Real receipts committed for Arms A-H (all `native_active=true` on B/C/E/G, exact GL res, `N=3`). Arm B within `<= 2%` of Arm A. Arm C vs Arm A `MAE <= 0.001`. Heap drop verified on `1.21.1`. |
| **Phase 2: Indirect Multi-Draw + Culling** | 1. `perf_terrain` v2 (`8x4x8` `ChunkRegion` arena, `glMultiDrawArraysIndirect` GL 4.4+ / `glMultiDrawElementsBaseVertex` GL 4.1, persistent-mapped ring, C11 worker pool, BFS visibility graph + fog occlusion + directional bucketing).<br>2. `perf_batch` v2 (entity/BE batching, `26.1.2` `Font.prepareText` + `GlCommandEncoder` staging ring).<br>3. `perf_cull` (async Amanatides-Woo 3D DDA + `512 B/section` occupancy bitset).<br>4. `perf_startup` v1 (`ResourceLocation`/`Identifier` interning + post-reload AST release). | **Arm C `>= 0.90x` Arm D median FPS** on `adais` (`1920x1080` and `3440x1440`) and `air` (`1920x1080`). Zero false entity culls (`MAE <= 0.001`). **Arm G `>= 0.90x` Arm H** on `26.1.2`. |
| **Phase 3: Full Parity + Content Diff Gate** | 1. `perf_terrain` v3 (biome-blended 4-corner tint, 7-facing-bucket culling, async translucent index-only re-sorting, animated-sprite visibility culling, direct `Bloodstream` G-buffer/shadow feed with shadow-caster frustum culling + packed G-buffer).<br>2. `perf_batch` v3 (`HUDCaching` 20 Hz dirty offscreen FBO + full `GLStateManager` elision).<br>3. `perf_startup` v2 (lazy `BakedModel` / `BlockStateModel` cache + parallel atlas decode/mipmaps).<br>4. `perf_sim` (fast full-cube collision, POI spatial hash, random-tick skipping).<br>5. Companion MIT ports `perf_worldgen` (`C2ME` own submods) and `perf_idle` (`Dynamic FPS` code only, no battery assets).<br>6. Wire all 5 ported content mods (`LaserIO`, `Ender IO`, `Refined Storage`, `Mekanism`, `JEI`) into Section 5 E2E pixel-diff suite. | **Arm C `>= 0.95x` Arm D median FPS** (target `>= 1.0x`), `<= 1.05x` RSS, `<= 0.75x` cold startup. **Arm E `>= 1.5x` Arm F** across Complementary Reimagined, BSL, and MakeUp Ultra Fast. All 52 Section 5 mod-port shots pass (`<= 0.002` full-frame MAE, `<= 0.001` cropped GUI/HUD MAE). Replace legacy receipts on `marrowmc.com` and close `BLK-010`. |
| **Phase 4: `1.7.10` Standalone Parity (`BLK-009`)** | 1. Land clean-room standalone `1.7.10` host launcher (zero Forge, zero `LWJGL3ify`) + FFP-to-GL3.3 core shader shim (closes `BLK-009`).<br>2. Hook `bao`, `bma`, `blo`, `bmh` (`DirectTessellator`), `bbu` (`FontRenderer`), `bbv` (`HUDCaching`), `bnn`, `bmk`, `bpz`.<br>3. Capture Arm I / J / K receipts on `adais` and `air` (plus `-hud20` and `-shaded` sub-arms). | `BLK-009` closed. **Arm J `>= 0.95x` Arm K (`Angelica 2.2.36`) median FPS** on `blood_bench_1_7_10` (`1920x1080` and `3440x1440`), `<= 0.5x` cold startup, `MAE <= 0.001` vs Arm I. |

---

## 8. Attribution & Clean-Room Checklist (Before Merging Any `mods/perf_*`)

- [ ] No `U+2014` em dashes, no model IDs/codenames, no third-party `.jar`/`.zip` files committed.
- [ ] For **direct 1:1 ports** (`perf_memory` from FerriteCore, `perf_worldgen` from `c2me-*`, `perf_idle` from Dynamic FPS code only, plus optional `1.7.10` `BugTorch`/`CoreTweaks`/`FoamFix` and `ISC` `BadOptimizations` if allow-listed):
  - [ ] Upstream `LICENSE` text and exact copyright notice copied verbatim into `mods/<name>/THIRD_PARTY_NOTICES.md`.
  - [ ] Clearly labeled as an unofficial Marrow port.
  - [ ] Zero nested non-permissive files imported (specifically excluding NightConfig `core`/`toml` and all 8 third-party libs from `C2ME`, excluding `assets/dynamic_fps/textures/battery/*` from `Dynamic FPS`, and verifying `FoamFix` `LICENSE.una` and `CoreTweaks` bundled deps).
- [ ] For **clean-room mods** (`perf_terrain`, `perf_batch`, `perf_startup`, `perf_cull`, `perf_sim`, `host/legacy17`):
  - [ ] Zero upstream source code, decompiled code, or assets copied from `Sodium`, `ImmediatelyFast`, `ModernFix`, `EntityCulling`, `Lithium`, `Sodium Extra`, `Iris`, `Continuity`, `Distant Horizons`, `zfastnoise`, `MoreCulling`, `Angelica`, `Celeritas`, `ArchaicFix`, `NotFine` (including its `CC-BY-SA` CTM assets), `Hodgepodge`, `GTNHLib`, or `LWJGL3ify`.
- [ ] Strict `Tier(dep) < Tier(pkg)` passes `marrow check .`.
- [ ] Zero Forge, NeoForge, Fabric, Quilt, Sodium, Iris, Mixin, or ASM hooks in `host/` or any Marrow package.
- [ ] Hot-path loops guarded by `@budget(max_heap_allocs: 0)` in `blood test` wrappers.
- [ ] Standalone `marrow bench-ab` receipts updated with `native_active: true`, exact GL resolution, `ALSOFT_DRIVERS=null`, `N=3` trials.