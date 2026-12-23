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
