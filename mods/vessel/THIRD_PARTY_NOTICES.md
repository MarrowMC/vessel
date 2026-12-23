# Third-Party Notices: `marrow/mods/vessel`

**Vessel** is the unified Marrow performance-suite pack (`mods/vessel`). It bundles
**4 verified MIT direct ports** (each labeled as an unofficial Marrow port, with
zero upstream Java binaries or assets redistributed) and **6 original clean-room
Marrow modules** authored from scratch in pure Blood.

**Strict license guarantee:** Zero `LGPL`, `GPL`, `AGPL`, `PolyForm`, `MPL`,
`CC-BY-NC`, or `ARR` (All Rights Reserved) code or assets are included in Vessel
or in any of its 10 bundled modules.

## Verified MIT Direct Ports (4 Modules)

Each entry below links to the module's own `THIRD_PARTY_NOTICES.md`, which preserves
the full verbatim upstream MIT license text, file-level provenance, and exclusion
record.

| Module | Upstream Project | Pinned Version & Commit | License | Copyright | Notice File |
|---|---|---|---|---|---|
| `ferrite` | `malte0811/FerriteCore` (`1.21.1`) | `v7.0.3` (`2026-01-25`), `fa7e105e8f21578765c94d9a07e45ddbc606b0db` | `MIT` | `Copyright (c) 2020 malte0811` | [`mods/ferrite/THIRD_PARTY_NOTICES.md`](../ferrite/THIRD_PARTY_NOTICES.md) |
| `dynamicfps` | `juliand665/Dynamic-FPS` (`main`) | `v3.11.10` (`2026-10-20`), `fa09373b4112c324468f32177dbaeafb5f469278` | `MIT` | `Copyright (c) 2019 - 2024 Julian Dunskus` | [`mods/dynamicfps/THIRD_PARTY_NOTICES.md`](../dynamicfps/THIRD_PARTY_NOTICES.md) |
| `badopt` | `imthosea/BadOptimizations` | `v2.2.3` (`2025-06-20`, final MIT pre-ISC), `e8b4b2b75b9617e6d162e5ad6e35f66f87b252ba` | `MIT` | `Copyright (c) 2025 Thosea` | [`mods/badopt/THIRD_PARTY_NOTICES.md`](../badopt/THIRD_PARTY_NOTICES.md) |
| `c2me` | `RelativityMC/C2ME-fabric` + `RelativityMC/FlowSched` | `0.4.0+beta.1` (`2026-06-21`, pre-LGPL), `3adfe25441e07cda2612f8a7ee2dedd6b65a8cbc`; FlowSched `57917476a31a4f7ae8ee18bc70d74ab130197071` | `MIT` | `Copyright (c) 2021-2026 ishland`; `Copyright (c) 2023 ishland` (FlowSched) | [`mods/c2me/THIRD_PARTY_NOTICES.md`](../c2me/THIRD_PARTY_NOTICES.md) |

### Key Exclusions & Pin Boundaries

- **`ferrite` (`FerriteCore v7.0.3`):** Unofficial Marrow port. Excludes all
  upstream Java sources, Forge/NeoForge/Fabric loader metadata and Mixin configs,
  `logo.png`, and Gradle build/wrapper files.
- **`dynamicfps` (`Dynamic-FPS v3.11.10`):** Unofficial code-only Marrow port
  (credits Julian Dunskus, LostLuma, and contributors). Excludes all upstream
  ARR battery PNGs and binary assets, Java sources, loader Mixins, Cloth Config
  screens, localization JSONs, and runtime native battery-library downloaders.
- **`badopt` (`BadOptimizations v2.2.3`):** Unofficial Marrow port pinned strictly
  to `v2.2.3`, the final MIT release before upstream relicensed `v3.0.0+` to `ISC`.
  Excludes all Java sources, icons, screenshots, Gradle wrappers, and loader
  manifests/Mixins.
- **`c2me` (`C2ME 0.4.0+beta.1` + `FlowSched`):** Unofficial Marrow port pinned
  strictly to `3adfe25441e07cda2612f8a7ee2dedd6b65a8cbc` (and `ver/1.21.1` commit
  `d06faf730725ac2e5874d694ccb28412eb655328` for `1.21.1` parallelism formula
  parity, `Copyright (c) 2021-2024 ishland`), strictly prior to upstream's
  `2026-11-11` relicense to `LGPL-3.0-only` (commit `22396244bf`). Hard-excludes:
  - `c2me-opts-accel-opencl/` (`All Rights Reserved`, never opened or ported).
  - All 8 bundled third-party Java libraries: `night-config:core:3.6.5` (LGPL-3.0,
    replaced by `packages/core/bcfg`), `night-config:toml:3.6.5` (LGPL-3.0,
    replaced by `packages/core/bcfg`), `asyncutil:0.1.0`, `exp4j:0.4.8`,
    `jctools-core:4.0.5`, `rxjava:3.1.12`, `reactive-streams:1.0.4`, and
    `caffeine:3.2.1`.
  - All loader/Mixin files, JARs, Gradle scripts, and upstream `assets/`.

## Original Clean-Room Marrow Modules (6 Modules)

All six modules below are original pure-Blood implementations authored from scratch
for Marrow under the `MIT` license with zero third-party source code or assets:

| Module | Minecraft Versions | Scope |
|---|---|---|
| `perf_terrain` | `1.21.1, 26.1.2` | Frustum/graph occlusion, dirty-section scheduling, and indirect draw batching. |
| `perf_batch` | `1.7.10, 1.21.1, 26.1.2` | Draw-call batching, streaming ring-buffer allocation, and GL state-diff elision. |
| `hudcache` | `1.7.10, 1.21.1, 26.1.2` | Offscreen 2D HUD compositor with dirty-state invalidation and refresh cadence. |
| `entitycull` | `1.7.10, 1.21.1, 26.1.2` | Tick-stamped 3D DDA (Amanatides-Woo) entity and block-entity occlusion culler. |
| `perf_startup` | `1.21.1, 26.1.2` | ResourceLocation interning, dynamic model cache, and lazy sorted asset index. |
| `perf_sim` | `1.21.1, 26.1.2` | AABB voxel sweep collision, chunk-section POI spatial hash, and tick timing wheel. |
