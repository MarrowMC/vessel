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
| `ferrite` | `malte0811/FerriteCore` (`1.21.1`) | `v7.0.3` (`2026-01-25`), `fa7e105e8f21578765c94d9a07e45ddbc606b0db` | `MIT` | `Copyright (c) 2020 malte0811` | [`mods/ferrite/THIRD_PARTY_NOTICES.md`](mods/ferrite/THIRD_PARTY_NOTICES.md) |
| `dynamicfps` | `juliand665/Dynamic-FPS` (`main`) | `v3.11.10` (`2026-10-20`), `fa09373b4112c324468f32177dbaeafb5f469278` | `MIT` | `Copyright (c) 2019 - 2024 Julian Dunskus` | [`mods/dynamicfps/THIRD_PARTY_NOTICES.md`](mods/dynamicfps/THIRD_PARTY_NOTICES.md) |
| `badopt` | `imthosea/BadOptimizations` | `v2.2.3` (`2025-06-20`, final MIT pre-ISC), `e8b4b2b75b9617e6d162e5ad6e35f66f87b252ba` | `MIT` | `Copyright (c) 2025 Thosea` | [`mods/badopt/THIRD_PARTY_NOTICES.md`](mods/badopt/THIRD_PARTY_NOTICES.md) |
| `c2me` | `RelativityMC/C2ME-fabric` + `RelativityMC/FlowSched` | `0.4.0+beta.1` (`2026-06-21`, pre-LGPL), `3adfe25441e07cda2612f8a7ee2dedd6b65a8cbc`; FlowSched `57917476a31a4f7ae8ee18bc70d74ab130197071` | `MIT` | `Copyright (c) 2021-2026 ishland`; `Copyright (c) 2023 ishland` (FlowSched) | [`mods/c2me/THIRD_PARTY_NOTICES.md`](mods/c2me/THIRD_PARTY_NOTICES.md) |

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

---

# Third-Party Notices: `marrow/mods/ferrite`

This package is an **unofficial MIT port** of **FerriteCore**
(`malte0811/FerriteCore`). It is not endorsed by or affiliated with `malte0811`.

## Upstream Pinned Reference

- Repository: `https://github.com/malte0811/FerriteCore`
- Branch: `1.21.1`
- Commit SHA: `fa7e105e8f21578765c94d9a07e45ddbc606b0db` (`v7.0.3`, `2026-01-25`, Minecraft `1.21.1`)
- SPDX License Identifier: `MIT`
- Upstream license file: `LICENSE` (`1,065` bytes, git blob SHA `bde7fc3cdb90c343323b9a1405850d10d5e1d34b`)

## Inspected Upstream Design Files

Only the upstream `LICENSE` and Java source design were read as static text to
reproduce the memory-reduction algorithms in pure Blood:

- `Common/src/main/java/malte0811/ferritecore/fastmap/FastMap.java`
- `Common/src/main/java/malte0811/ferritecore/fastmap/FastMapKey.java`
- `Common/src/main/java/malte0811/ferritecore/fastmap/BinaryFastMapKey.java`
- `Common/src/main/java/malte0811/ferritecore/fastmap/CompactFastMapKey.java`
- `Common/src/main/java/malte0811/ferritecore/fastmap/PropertyIndexer.java`
- `Common/src/main/java/malte0811/ferritecore/fastmap/table/FastmapNeighborTable.java`
- `Common/src/main/java/malte0811/ferritecore/fastmap/table/CrashNeighborTable.java`
- `Common/src/main/java/malte0811/ferritecore/fastmap/table/NeighborTableBase.java`
- `Common/src/main/java/malte0811/ferritecore/ducks/FastMapStateHolder.java`
- `Common/src/main/java/malte0811/ferritecore/impl/StateHolderImpl.java`
- `Common/src/main/java/malte0811/ferritecore/impl/Deduplicator.java`
- `Common/src/main/java/malte0811/ferritecore/impl/BlockStateCacheImpl.java`
- `Common/src/main/java/malte0811/ferritecore/mixin/config/FerriteConfig.java`
- `Common/src/main/java/malte0811/ferritecore/mixin/mrl/ModelResourceLocationMixin.java`
- `Common/src/main/java/malte0811/ferritecore/hash/VoxelShapeHash.java`
- `Common/src/main/java/malte0811/ferritecore/hash/ArrayVoxelShapeHash.java`
- `Common/src/main/java/malte0811/ferritecore/hash/DiscreteVSHash.java`
- `Common/src/main/java/malte0811/ferritecore/hash/SliceShapeHash.java`
- `Common/src/test/java/malte0811/ferritecore/fastmap/FastMapTest.java`

Note: Upstream `1.21.1` (`v7.0.3`) provides `BinaryFastMapKey` (power-of-two bitmask)
and `CompactFastMapKey` (dense mixed-radix stride). This Marrow port implements both
and also exposes `KeyMode.Linear` as an explicit dense delta-stride variant.

## Provenance and Exclusions

- **Zero upstream Java source copied:** All `.blood` files in this package are
  Blood implementations written for this unofficial MIT port with zero Forge,
  NeoForge, Fabric, Quilt, Mixin, or ASM hooks.
- **Excluded upstream files (never bundled in Marrow):**
  - All `Common/src/**/*.java`, `Fabric/**`, and `NeoForge/**` source files
  - All `*.mixin.json`, `fabric.mod.json`, `neoforge.mods.toml`, and `pack.mcmeta` files
  - `Common/src/main/resources/logo.png` and Gradle build/wrapper files

## Upstream Credits

Credit and thanks to **malte0811** for creating and maintaining FerriteCore under
the MIT License.

## Upstream MIT License (`LICENSE`)

```text
MIT License

Copyright (c) 2020 malte0811

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

---

# Third-Party Notices: `marrow/mods/dynamicfps`

This package is an **unofficial MIT port** of **Dynamic FPS**
(`juliand665/Dynamic-FPS`). It is not endorsed by or affiliated with Julian
Dunskus or LostLuma.

## Upstream Pinned Reference

- Repository: `https://github.com/juliand665/Dynamic-FPS`
- Branch `main`: commit `fa09373b4112c324468f32177dbaeafb5f469278` (`v3.11.10`,
  `2026-10-20`)
- SPDX license identifier: `MIT`
- Copyright: `Copyright (c) 2019 - 2024 Julian Dunskus`
- Upstream license file: `LICENSE` (`1,078` bytes, git blob SHA
  `21a2ab59e2b6cf46c4ac7b6012b1d4e99ce2d555`)

## Provenance and Mapping Notes

- **Zero upstream Java source copied:** All `.blood` files in this package are
  Blood implementations written for this unofficial MIT port with `caps: []`
  and zero third-party loader, Mixin, or native-download hooks.
- **State naming:** `PowerState.OnBattery` maps 1:1 to upstream
  `PowerState.UNPLUGGED`. The `bcfg` codec emits `states.on_battery` and accepts
  `states.unplugged` as an alias when decoding.
- **Config mapping:** `IdleConfig.abandoned_after_sec` maps 1:1 to upstream
  `idle.timeout` (default `300` seconds). `StateConfig.run_garbage_collector`
  maps 1:1 to upstream `Config.runGarbageCollector`, and `decode_config` also
  accepts legacy `run_gc_on_unfocus`, `idle_time`, `idle_time_sec`, and
  `volume_multiplier` keys.
- **Excluded upstream files:** All Java sources, Gradle build metadata, Fabric
  and NeoForge loader mixins, Cloth Config screens, localization JSONs, and
  runtime native battery-library downloaders are excluded.

## Upstream Credits

Credit and thanks to **Julian Dunskus** (`juliand665`), **LostLuma**, and the
Dynamic FPS contributors for creating and maintaining Dynamic FPS under the MIT
License.

## Upstream MIT License (`LICENSE`)

```text
MIT License

Copyright (c) 2019 - 2024 Julian Dunskus

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

---

# Third-Party Notices: `marrow/mods/badopt`

This package is an **unofficial MIT port** of
**BadOptimizations** by Thosea (`https://github.com/imthosea/BadOptimizations`).
It is not endorsed by or affiliated with Thosea.

## Upstream Pinned Reference

- Repository: `imthosea/BadOptimizations` (canonical GitHub slug for author Thosea)
- Pinned release tag: `v2.2.3` (`2025-06-20`)
- Pinned commit SHA: `e8b4b2b75b9617e6d162e5ad6e35f66f87b252ba`
- Verified SPDX license identifier: `MIT`
- Copyright notice: `Copyright (c) 2025 Thosea`
- Upstream license file: `LICENSE` (`1,072` bytes, git blob SHA
  `8cc0e77034768a03f85e622519b7576f7534824c`)

Note on upstream repository slug and later license change: `Thosea/BadOptimizations`
does not exist on GitHub; the canonical repository is `imthosea/BadOptimizations`.
Upstream later relicensed `v3.0.0+` (`main` `06404f2d6680e8e606ac54aaa2a69e6040fc2303`)
to `ISC`. This port is strictly pinned to the final MIT-licensed release `v2.2.3`
(`e8b4b2b75b9617e6d162e5ad6e35f66f87b252ba`).

## Provenance and Exclusions

- **Zero upstream Java source copied:** All `.blood` files in this package are
  Blood implementations written for this unofficial MIT port.
- **Zero upstream binary assets copied:** No upstream icons, screenshots, Gradle
  wrappers, or loader manifests (`fabric.mod.json`, `mods.toml`, Mixin configs,
  access wideners) are bundled.
- **Configuration compatibility:** Upstream config `v3` removed
  `enable_fps_string_caching`. Marrow retains `enable_fps_string_caching` and
  `enable_remove_redundant_block_entity_checks` as compatibility toggles alongside
  all upstream `v2.2.3` keys (defaulting both to `true` when reading upstream
  `badoptimizations.txt` files).

## Upstream Credits

Credit and thanks to **Thosea** (`imthosea`) for creating and maintaining
BadOptimizations.

## Upstream MIT License (`LICENSE`, `v2.2.3`)

```text
The MIT License (MIT)

Copyright (c) 2025 Thosea

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
```

---

# Third-Party Notices: `marrow/mods/c2me`

This package is an **unofficial Marrow port** (part of the unified **Vessel**
performance mod) of the core chunk-generation scheduler, thread-pool sizing
heuristic, and lock-striping configuration from **C2ME**
(`RelativityMC/C2ME-fabric`) and its **FlowSched** submodule
(`RelativityMC/FlowSched`). It is not endorsed by or affiliated with
RelativityMC or ishland.

## Upstream Pinned References (Strictly Pre-Relicense MIT)

- **Primary (`26.1.2`):** `RelativityMC/C2ME-fabric`, branch `preview/26.1.2`,
  tag `0.4.0+beta.1`, commit `3adfe25441e07cda2612f8a7ee2dedd6b65a8cbc`
  (`2026-06-21T13:58:43Z`, Minecraft `26.1.2`)
  - SPDX identifier: `MIT` (all submods except the excluded proprietary
    `c2me-opts-accel-opencl/` directory)
  - `LICENSE.md`: `609` bytes, git blob SHA
    `8b5472a6f6c400b1610a1375d663ab1638c1fe91`
  - `licenses/LICENSE-MIT.txt`: `1,079` bytes, git blob SHA
    `c2d8653bf438557d17627786a9e262c2166dbe57`
    (`Copyright (c) 2021-2026 ishland`)
  - Verified `licenses/` contains only `LICENSE-MIT.txt` and `LICENSE-ARR.txt`
    (no LGPL license files). `src/main/resources/fabric.mod.json`,
    `c2me-base/src/main/resources/fabric.mod.json`, and
    `c2me-rewrites-chunk-system/src/main/resources/fabric.mod.json` all declare
    `"license": "MIT"`.
  - Every inspected Java source file header in `c2me-base`,
    `c2me-rewrites-chunk-system`, `c2me-opts-scheduling`, and
    `c2me-opts-chunkio` carries the MIT license header.
- **Secondary (`1.21.1` parallelism formula parity):**
  `RelativityMC/C2ME-fabric`, branch `ver/1.21.1`, commit
  `d06faf730725ac2e5874d694ccb28412eb655328` (`2026-05-22T09:38:16Z`,
  Minecraft `1.21.1`)
  - SPDX identifier: `MIT`
  - `LICENSE`: `1,079` bytes, git blob SHA
    `ed878df08e4ac26ad5e6b9e98faf9fd61ffd7608`
    (`Copyright (c) 2021-2024 ishland`)
- **Submodule (`FlowSched`):** `RelativityMC/FlowSched`, commit
  `57917476a31a4f7ae8ee18bc70d74ab130197071` (pinned inside
  `C2ME-fabric` `3adfe25441e07cda2612f8a7ee2dedd6b65a8cbc`)
  - SPDX identifier: `MIT`
  - `LICENSE`: `1,064` bytes, git blob SHA
    `a776dfef2433fc9788598f7c95f25e83398d9c8a`
    (`Copyright (c) 2023 ishland`)

### Upstream Relicensing Boundary

Starting at commit `22396244bf` on `2026-11-11T13:55:14Z`
(`change: relicense to LGPL-3.0-only part 1`), `RelativityMC/C2ME-fabric`
relicensed `dev/26.4.1` and later `0.4` branches to `LGPL-3.0-only`.
**Zero** source files from `22396244bf` or any later `LGPL-3.0-only` commit or
branch were inspected, copied, or ported into `mods/c2me`. Do not update this
package from any post-`2026-11-11` upstream commit.

## Provenance and Strict Exclusions

- **Only MIT core submod logic ported (to pure Blood):**
  - `c2me-base`: `C2MEConstants.java`, `ModuleEntryPoint.java` (parallelism
    expression and defaults), `GlobalExecutors.java` (priority clamping),
    `config/ConfigSystem.java` (`LongChecks.THREAD_COUNT` bounds),
    `scheduler/SchedulingManager.java` (priority and sync-load radius 8 boost),
    `scheduler/LockTokenImpl.java` (`world_id`, chunk pos, `WorldGen`/`Lighting`
    usage).
  - `c2me-rewrites-chunk-system`: `Config.java` (defaults),
    `NewChunkStatus.java`, `statuses/VanillaWorldGenerationDelegate.java`
    (radius/area lock acquisition and generation vs loading dependency radii),
    `structs/ChunkSystemExecutors.java` (background priority 15).
  - `c2me-opts-scheduling` and `c2me-opts-chunkio`: `Config.java` (default
    constants only).
  - `FlowSched`: `executor/ExecutorManager.java` (all-or-nothing multi-token
    `tryLock` with rollback on contention), `executor/BucketTaskPriorityQueue.java`
    (64-bucket priority range).
- **Hard-excluded upstream proprietary directory (never opened or ported):**
  - `c2me-opts-accel-opencl/` (`All Rights Reserved`,
    `licenses/LICENSE-ARR.txt`).
- **Hard-excluded bundled third-party Java libraries (all 8 excluded):**
  1. `com.electronwill.night-config:core:3.6.5` (NightConfig; upstream
     `LGPL-3.0`; replaced by Marrow's pure-Blood `packages/core/bcfg`).
  2. `com.electronwill.night-config:toml:3.6.5` (NightConfig TOML; upstream
     `LGPL-3.0`; replaced by `packages/core/bcfg`).
  3. `com.ibm.async:asyncutil:0.1.0` (no top-level `LICENSE` in nested JAR).
  4. `net.objecthunter:exp4j:0.4.8` (expression evaluator; replaced by fixed
     pure-Blood formula in `lib.blood`).
  5. `org.jctools:jctools-core:4.0.5` (lock-free Java queues; replaced by
     deterministic pre-allocated Blood SoA storage).
  6. `io.reactivex.rxjava3:rxjava:3.1.12` (`Apache-2.0`; not used or ported).
  7. `org.reactivestreams:reactive-streams:1.0.4` (not used or ported).
  8. `com.github.ben-manes.caffeine:caffeine:3.2.1` (`Apache-2.0`; not used or
     ported).
- **Other excluded upstream files:**
  - `com.github.bawnorton.mixinsquared:mixinsquared-fabric:0.3.7-beta.1`,
    `fabric-loader`, `fabric-api`, `lwjgl`, `commons-compress`, `junit`.
  - All `**/mixin/**` classes, ASM transformers, access wideners, Gradle
    scripts, JAR archives, and upstream `assets/`.

## Upstream Credits

Credit and thanks to **ishland** and the **RelativityMC** contributors for
creating and maintaining C2ME and FlowSched under the MIT License.

## Upstream MIT License: `RelativityMC/C2ME-fabric` (`licenses/LICENSE-MIT.txt`)

```text
The MIT License (MIT)

Copyright (c) 2021-2026 ishland

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
```

(The `ver/1.21.1` reference commit `d06faf730725ac2e5874d694ccb28412eb655328`
uses the identical MIT license text with `Copyright (c) 2021-2024 ishland`.)

## Upstream MIT License: `RelativityMC/FlowSched` (`LICENSE`)

```text
MIT License

Copyright (c) 2023 ishland

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
```
