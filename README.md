# Vessel

The performance mod for [Marrow](https://github.com/MarrowMC/marrow), for Minecraft 26.4.1. All performance work for Marrow lives here.

**Status: live on Minecraft 26.4.1.** Vessel `v0.0.3` pairs with Marrow `v0.3.23+` (Blood `0.0.29`) on Vulkan (Windows and Linux) and native Metal 3 (macOS). Note that `v0.0.2` predates Marrow's hyphenated mod-ID rule (`[a-z][a-z0-9-]{1,62}`); use `v0.0.3+` on Marrow `0.3.23+`. Note that [`MarrowMC/marrow#355`](https://github.com/MarrowMC/marrow/pull/355) (Hi-Z software occlusion, `zbuf` reuse, and the motion-budget gate), measured below at `d3f39e78`, landed right after `v0.3.6` and ships in the next Marrow patch release.

## Measured Minecraft 26.4.1 benchmarks

All runs below are pinned to `MarrowMC/marrow@d3f39e78` and `MarrowMC/vessel@2a18606` (same mod code as `v0.0.2`; `ebf7a67` only bumped version strings), with a separate complete `df001cf7` reference block for `adais`. Every timed Marrow run uses stock defaults (zero `-Dmarrow.accel.*` flags), unified `bench-probe.jar` (`present_hook_kind=4`), identical `world_bench264` (seed `2641`, time `4500`), silent audio (`ALSOFT_DRIVERS=null`), and locked `options.txt` (verified post-run). Fabric Loader `0.20.1` + Sodium `0.9.4+mc26.4` (and the 5-mod stack: Sodium `0.9.4`, Lithium `0.27.1`, FerriteCore `9.0.0`, ImmediatelyFast `1.18.0`, EntityCulling `1.12.3`, plus Fabric API `0.170.1+26.4.1`) ran strictly black-box.

Values are `median_of_n` across strictly clean, interleaved 10 s trials (`300` warmup frames on GPU hosts, `60` on `vps`). Compact machine-readable aggregates live in [`bench/ab_parity.json`](bench/ab_parity.json), and full per-host receipts live in [`MarrowMC/marrow/tests/bench/receipts`](https://github.com/MarrowMC/marrow/tree/main/tests/bench/receipts).

| Device | Hardware (backend) | Status (`d3f39e78`) | Clean trials | Result vs `sodium_vk` | S1 Avg FPS (Vanilla / Sodium / Vessel) |
| --- | --- | --- | --- | --- | --- |
| `adais` | Ryzen 9 9950X3D, RTX 5070 Ti (Vulkan) | Partial (host contention) | 29/94 | S1 + S2 ahead (see `df001cf7` 97/97 ref below) | 1,495.0 / 1,538.9 / **2,117.8** (+37.6%) |
| `blade` | i7-12800H, RTX 3080 Ti Laptop (Vulkan) | Complete | 99/99 | 11/11 suites (avg, med, P1): +23.6% to +75.1% avg | 644.3 / 637.9 / **807.6** (+26.6%) |
| `air` | Apple M4, 10-core GPU, fanless (Metal 3) | Complete | 71/71 | 27/27 avg/med/P1 cells (8/8 uncapped +14.2% to +75.8% avg; S4e 120 Hz cap) | 1,207.7 / 1,592.8 / **2,653.5** (+66.6%) |
| `vps` | 2 vCPU EPYC-Rome, Mesa 25.0.7 (**software rendering, no GPU**) | Complete | 52/52 | 5/5 vs both `sodium_vk` (+21.9% to +37.8%) and `sodium_gl` (+10.3% to +25.5%) | 24.9 / 36.5 / **46.8** (+28.2%) |

### `adais`: RTX 5070 Ti (Windows 11 Pro, NVIDIA 617.42, 4 GiB G1GC)

The `d3f39e78` run is **partial** (`29/94` clean: `S1` `13/15`, `S2` `14/15`, `S3` `2/12`) because sustained host contention stopped the remaining suites. In `S3` (`1080p` RD 12 offscreen `inFlight=2`), only `vanilla_vk` (`1/3`, 4,363.7 avg) and `marrow_bare_vk` (`1/3`, 4,585.7 avg) completed cleanly; `sodium_vk` and `marrow_vessel_vk` are `0/3`.

| Suite (`d3f39e78`, partial) | Clean | Vanilla VK | Sodium VK | Sodium stack VK | Vessel VK (vs Sodium VK) | Vessel P1 (vs Sodium VK / stack) |
| --- | --- | --- | --- | --- | --- | --- |
| S1 1080p RD 12 VK | 13/15 | 1,495.0 (n=2) | 1,538.9 (n=3) | 1,563.5 (n=3) | **2,117.8** (n=3, +37.6%) | **787.0** (+16.1% / +8.0%) |
| S2 1080p RD 12 DXGI | 14/15 | 2,367.7 (n=3) | 2,418.9 (n=3) | 2,518.0 (n=3) | **3,451.6** (n=2, +42.7%) | 873.2 (+7.3% / -3.3%) |

<details>
<summary>Complete <code>adais</code> reference run at <code>df001cf7</code> (pre-<code>#355</code>, 97/97 clean + 1/1 opt-in ablation, 12/13 Vulkan suites won)</summary>

| Suite (`df001cf7`) | n | Vanilla VK | Sodium VK | Vessel VK (vs Sodium VK) | P1 low (Sodium -> Vessel) |
| --- | --- | --- | --- | --- | --- |
| S1 1080p RD 12 VK | 3 | 1,477.9 | 1,510.5 | **2,051.1** (+35.8%) | 661.6 -> **787.0** (+19.0%) |
| S2 1080p RD 12 DXGI | 3 | 2,480.3 | 2,536.0 | **3,636.2** (+43.4%) | 932.1 -> **1,089.7** (+16.9%) |
| S3 1080p RD 12 offscreen (if=2) | 3 | 4,940.3 | 5,121.0 | **10,210.9** (+99.4%) | 1,972.0 -> **2,867.0** (+45.4%) |
| 3440x1440 RD 12 VK | 2 | 960.1 | 998.0 | **1,249.4** (+25.2%) | 511.8 -> **558.9** (+9.2%) |
| 3440x1440 RD 12 DXGI | 2 | 2,272.4 | 2,281.7 | **3,418.3** (+49.8%) | 841.8 -> **1,055.1** (+25.3%) |
| 1080p RD 24 VK | 2 | 1,175.3 | 1,433.9 | **1,916.4** (+33.6%) | 680.2 -> **733.1** (+7.8%) |
| 1080p RD 24 DXGI | 2 | 1,995.2 | 2,389.9 | **3,665.3** (+53.4%) | 877.7 -> **1,140.8** (+30.0%) |
| 1080p RD 24 offscreen (if=2) | 1 | 3,434.0 | 4,206.0 | **9,299.4** (+121.1%) | 1,748.9 -> **2,801.1** (+60.2%) |
| 1080p RD 12 HUD+clouds VK | 2 | 1,321.4 | 1,394.7 | **1,868.9** (+34.0%) | 669.5 -> **719.2** (+7.4%) |
| 1080p RD 12 HUD+clouds DXGI | 1 | 2,229.7 | 2,204.9 | **3,125.4** (+41.7%) | 809.2 -> **934.8** (+15.5%) |
| 1080p RD 12 pan 36 deg/s VK | 2 | 1,353.2 | 1,420.1 | **1,762.1** (+24.1%) | 635.9 -> **661.2** (+4.0%) |
| 1080p RD 12 pan 36 deg/s DXGI | 2 | 2,288.7 | 2,347.3 | **3,027.0** (+29.0%) | 818.1 -> **867.6** (+6.0%) |
| 1080p RD 12 flight DXGI (pre-#355) | 2 | 2,505.4 | 2,593.7 | 1,986.3 (-23.4%) | 852.3 -> 670.0 (-21.4%) |

- `sodium_stack_vk` (n=3): S1 1,542.9 avg / 723.1 P1 (Vessel +32.9% avg / +8.8% P1); S2 2,614.3 avg / 977.3 P1 (Vessel +39.1% avg / +11.5% P1).
- `sodium_gl` S1 (n=1): 1,253.8 avg / 601.3 P1 (Vessel VK +63.6% avg).
- **Opt-in ablation (not a default row):** S1 default VK with `-Dmarrow.accel.async_present=true` (n=1) reached 2,612.8 avg / 3,005.7 med / 1,221.8 P1 / 609.9 P0.1 (+27.4% avg vs stock Vessel, +73.0% vs `sodium_vk`).

</details>

### `blade`: RTX 3080 Ti Laptop (Windows 11 Pro, NVIDIA 621.47, 1920x1080, 4 GiB G1GC)

| Suite | n | Vanilla VK | Sodium VK | Vessel VK (vs Sodium VK) | P1 low (Sodium -> Vessel) | P0.1 low (Sodium -> Vessel) |
| --- | --- | --- | --- | --- | --- | --- |
| S1 RD 12 VK | 3 | 644.3 | 637.9 | **807.6** (+26.6%) | 360.9 -> **460.6** (+27.6%) | 233.5 -> 360.1 (+54.2%) |
| S2 RD 12 DXGI | 3 | 1,597.3 | 1,664.3 | **2,302.3** (+38.3%) | 671.9 -> **702.0** (+4.5%) | 363.2 -> 290.7 (-20.0%) |
| S3 RD 12 offscreen (if=2) | 3 | 3,095.6 | 3,296.1 | **5,772.7** (+75.1%) | 1,272.8 -> **2,411.4** (+89.5%) | 564.8 -> 644.5 (+14.1%) |
| S4 RD 12 flight DXGI | 3 | 1,429.2 | 1,290.4 | **1,929.3** (+49.5%) | 430.7 -> **575.9** (+33.7%) | 190.2 -> 226.2 (+18.9%) |
| S4 RD 12 pan 36 deg/s DXGI | 3 | 1,352.0 | 1,371.2 | **1,907.8** (+39.1%) | 565.0 -> **587.5** (+4.0%) | 403.6 -> 326.3 (-19.2%) |
| S4 RD 12 pan 36 deg/s VK | 2 | 583.7 | 576.3 | **712.1** (+23.6%) | 335.0 -> **355.8** (+6.2%) | 154.1 -> 237.9 (+54.4%) |
| S4 RD 12 HUD+clouds VK | 2 | 582.6 | 577.9 | **766.3** (+32.6%) | 337.4 -> **454.0** (+34.6%) | 237.5 -> 336.7 (+41.7%) |
| S4 RD 12 HUD+clouds DXGI | 2 | 1,431.6 | 1,451.2 | **2,026.8** (+39.7%) | 613.7 -> **661.6** (+7.8%) | 383.6 -> 292.9 (-23.6%) |
| S4 RD 24 VK | 2 | 547.0 | 607.0 | **762.1** (+25.6%) | 390.4 -> **437.4** (+12.0%) | 315.4 -> 329.5 (+4.5%) |
| S4 RD 24 DXGI | 2 | 1,173.0 | 1,402.0 | **2,061.5** (+47.0%) | 607.2 -> **801.3** (+32.0%) | 385.8 -> 491.2 (+27.3%) |
| S4 RD 24 offscreen (if=2) | 2 | 1,897.0 | 2,466.0 | **3,990.4** (+61.8%) | 880.6 -> **1,441.5** (+63.7%) | 453.9 -> 509.5 (+12.3%) |

Against `sodium_stack_vk`, Vessel leads avg FPS on all 3 tested suites: S1 807.6 vs 637.4 (+26.7%, P1 +24.5%), S2 2,302.3 vs 1,690.5 (+36.2%, P1 -1.2%), and `hud_dxgi` 2,026.8 vs 1,505.3 (+34.6%, P1 -1.8%). Against `sodium_gl` on S1 (n=1, 561.2 avg), Vessel is +43.9%.

### `air`: Apple M4 (macOS 27.0.1, 24 GiB unified, native Metal 3 vs MoltenVK 1.4.2, 4 GiB G1GC)

| Suite | n | Vanilla VK | Sodium VK | Vessel Metal 3 (vs Sodium VK) | P1 low (Sodium -> Vessel) | P0.1 low (Sodium -> Vessel) |
| --- | --- | --- | --- | --- | --- | --- |
| S1 720p RD 12 (if=2) | 3 | 1,207.7 | 1,592.8 | **2,653.5** (+66.6%) | 805.2 -> **1,138.3** (+41.4%) | 672.9 -> 878.5 (+30.6%) |
| S2 1080p RD 12 (if=2) | 3 | 985.6 | 1,272.0 | **2,138.0** (+68.1%) | 642.3 -> **871.8** (+35.7%) | 297.5 -> 347.8 (+16.9%) |
| S3 720p RD 20 (if=2) | 3 | 650.6 | 1,110.6 | **1,268.5** (+14.2%) | 654.3 -> **697.5** (+6.6%) | 608.4 -> 567.5 (-6.7%) |
| S4a 720p RD 12 HUD+clouds | 2 | 1,005.2 | 1,186.6 | **2,006.0** (+69.0%) | 529.4 -> **850.3** (+60.6%) | 275.5 -> 338.2 (+22.8%) |
| S4b 720p RD 12 pan 36 deg/s | 2 | 978.8 | 1,210.0 | **2,126.8** (+75.8%) | 503.1 -> **859.1** (+70.8%) | 292.1 -> 331.2 (+13.4%) |
| S4c 720p RD 12 (if=1) | 2 | 291.1 | 364.6 | **521.1** (+42.9%) | 133.9 -> **154.9** (+15.7%) | 119.8 -> 116.6 (-2.6%) |
| S4d 720p RD 12 (if=3) | 1 | n/a | 1,584.4 | **2,602.7** (+64.3%) | 808.3 -> **1,090.3** (+34.9%) | 688.8 -> 781.3 (+13.4%) |
| S4e 720p RD 12 CAMetalLayer | 1 | 120.0 | 120.1 | 120.1 (0.0%, cap) | 102.9 -> **103.7** (+0.8%) | 101.8 -> 102.5 (+0.7%) |
| S4f 720p RD 12 flight | 2 | 987.2 | 1,282.2 | **1,647.0** (+28.5%) | 551.4 -> **734.6** (+33.2%) | 138.2 -> 195.7 (+41.6%) |

On S1, Vessel Metal 3 also beats `sodium_stack_vk` (1,625.4 avg, +63.2%; P1 +39.0%) and `sodium_gl` (n=1, 410.2 avg, +546.8%). Vessel on MoltenVK (`marrow_vessel_vk`) reached 2,505.4 avg on S1 (n=2) and 1,260.1 avg on S3 (n=1). On S4c (`if=1`), `sodium_gl` (n=2) scored 375.9 avg / 178.8 P1.

### `vps`: 2 vCPU software rendering (Debian 13, Mesa 25.0.7 Lavapipe/llvmpipe, no hardware GPU)

**Software rendering only** (LLVM 19.1.7, 256-bit AVX2, `-Xms512M -Xmx1536M`, Xvfb). Do not compare these FPS values directly with hardware-GPU machines.

| Suite | n | Vanilla VK | Sodium VK | Sodium GL | Vessel VK (vs VK / GL) | Vessel P1 (vs VK / GL) |
| --- | --- | --- | --- | --- | --- | --- |
| S1 640x360 RD 6 static | 3 | 24.9 | 36.5 | 37.3 | **46.8** (+28.2% / +25.5%) | **30.4** (+27.4% / +21.4%) |
| S2 640x360 RD 6 HUD+clouds | 3 | 20.4 (n=2) | 26.0 | 28.5 | **34.4** (+32.3% / +20.6%) | **23.7** (+34.0% / +15.5%) |
| S3 640x360 RD 8 / SD 8 static | 3 | 20.1 (n=2) | 25.8 | 28.5 | **31.4** (+21.9% / +10.3%) | **22.6** (+29.8% / +9.3%) |
| S4 854x480 RD 6 static | 2 | 21.3 (n=1) | 27.7 | 29.3 | **36.6** (+32.0% / +24.8%) | **22.9** (+28.5% / +19.4%) |
| S5 640x360 RD 6 pan 36 deg/s | 2 | 22.8 (n=1) | 31.7 | 35.1 | **43.6** (+37.8% / +24.4%) | **26.0** (+30.2% / +30.0%) |

### Visual parity (RGB MAE / 255 vs `vanilla_vk`)

Marrow preserves vanilla's sub-texel antialiased sampling, so Vessel matches the vanilla run-to-run noise floor (wandering rabbits and minor cloud drift). Sodium defaults `pixel_filtering_mode: "NEAREST"` in `sodium-options.json` (while both lock `textureFiltering:0` in `options.txt`), which produces sharper 1 px texel-edge differences against vanilla.

| Device (S1) | Vanilla self-diff (full / upper) | Vessel (full / upper) | Sodium VK (full / upper) |
| --- | --- | --- | --- |
| `adais` (`d3f39e78`) | 0.1340 / 0.0218<sup>*</sup> | **0.1147** / **0.0185** | 1.8787 / 0.7541 |
| `blade` | 0.0355-0.0654 / 0.0321-0.0404 | **0.0209** / **0.0001** | 1.7661 / 0.7672 |
| `air` (Metal 3) | 0.1418 / 0.0315 | **0.1269** / **0.0219** | 2.1935 / 1.2073 |
| `vps` | 0.1800-0.3517 / 0.0113-0.1289 | **0.3707** / **0.1099** (upper-44%: 0.0000) | 1.8784 / 1.0173 |

Across all 9 `air` suites, Vessel Metal 3 full-frame MAE is 0.0100-0.2191 (upper-half <= 0.0537) vs Sodium's 1.6697-2.4388. Across all 13 `adais` `df001cf7` Vulkan suites, Vessel is 0.0076-0.2965 vs Sodium's 1.6082-1.9929. On `vps`, all static no-cloud Vessel captures (S1, S3, S4) have upper-44% MAE `0.0000`. <sup>*</sup>`adais` S1 `vanilla_vk` `t2` was excluded from timing aggregates for host contention; clean S2 vanilla self-diff is 0.3329 / 0.0026.

### VRAM and memory

- **`adais` (RTX 5070 Ti):** S1 WDDM dedicated VRAM is **265.2 MiB** vs 553.2 MiB vanilla (-52.1%) and 457.2 MiB `sodium_vk` (-42.0%; on `df001cf7`, 265.2 vs 585.5 MiB, -54.7%). Steady private memory is -356.5 MB (S1) and -501.7 MB (S2) vs `sodium_vk` (-312.8 to -611.8 MB across all 13 `df001cf7` Vulkan suites), while steady RSS is +199.8 MB (S1) and +17.2 MB (S2).
- **`blade` (RTX 3080 Ti Laptop):** App VRAM delta (`nvidia-smi`, separate 12 s runs) is **275 MiB** on both S1 and S2: -51.2% / -51.9% vs vanilla (563 / 572 MiB) and -53.8% / -41.1% vs `sodium_vk` (595 / 467 MiB). Peak private memory is 530.5 to 755.3 MB (8.4% to 11.5%) lower than `sodium_vk` in 11/11 suites; steady RSS is 5.8 to 121.2 MB lower in 11/11 suites.
- **`air` (Apple M4):** Peak memory footprint (`footprint_mb_peak`) is **563.2 to 711.9 MB lower** than `sodium_vk` in 9/9 suites, and steady RSS is 291.3 to 430.8 MB lower in 9/9 suites.
- **`vps` (software rendering):** Steady RSS is 39.7 to 124.5 MB lower than `sodium_vk` in 5/5 suites, and lower than `sodium_gl` in 4/5 suites by median (S4 is +23.5 MB).

### Caveats and trailing metrics

- **`adais` partial `d3f39e78` and pre-`#355` `fly_dxgi`:** Only `29/94` clean trials finished at `d3f39e78` (`S1` `13/15`, `S2` `14/15`, `S3` `2/12`) due to host contention; on S2, Vessel's `n=2/3` P1 is -3.3% vs `sodium_stack_vk` (873.2 vs 902.9). In the complete `df001cf7` reference (`97/97`), `fly_dxgi` was the sole losing Vulkan suite (-23.4% avg, -21.4% P1 vs `sodium_vk`) before `#355` landed; `#355` is verified on `blade` and `air` flight suites and still pending re-run on `adais`. The `async_present` result is opt-in only, not a default.
- **`blade` DXGI tail lows and cold startup:** Vessel trails `sodium_vk` on P0.1 low in 3 RD 12 DXGI suites: S2 (-20.0%, or -21.9% vs stack), `pan_dxgi` (-19.2%), and `hud_dxgi` (-23.6%, or -27.8% vs stack); it wins P0.1 on the other 8/11 suites. Against `sodium_stack_vk`, P1 is -1.2% on S2 and -1.8% on `hud_dxgi`. `cold_startup_ms` is +4.0% to +9.6% vs `sodium_vk` (slower), while beating `sodium_stack_vk` by 6.8% to 10.4% (-6.8% to -10.4%).
- **`air` 120 Hz OS cap and tail lows:** On macOS 27.0.1, `WindowServer` caps hidden/unfocused `CAMetalLayer.nextDrawable` at 120 Hz (S4e: 120.06 vs 120.06 avg FPS; `cold_startup_ms` is +1.5% at n=1, while Vessel is 9.8% to 13.9% faster (-9.8% to -13.9%) on the 8 uncapped suites). `sodium_vk` edges Vessel on P0.1 in S3 (-6.7%) and S4c (-2.6%); Vessel wins P0.1 in the other 7/9 suites. On S4c (`if=1`), `sodium_gl` has higher P1 (178.8 vs 154.9 FPS, -13.4%) at lower avg (375.9 vs 521.1 FPS).
- **`vps` software rendering and S4 RSS:** All `vps` runs use CPU rasterization (Lavapipe/llvmpipe) with no hardware GPU. On S4 (854x480), Vessel's steady RSS is +23.5 MB vs `sodium_gl` (and S1 mean RSS is +40.0 MB vs `sodium_gl`, while median is -9.2 MB); S4 P0.1 is -8.0% vs `sodium_vk` and -1.4% vs `sodium_gl`.

## What is here

- `mods/` holds eleven Blood mods: ten feature modules and `vessel`, the umbrella pack that bundles them. Their fused union is `caps: [.Render, .Input, .Hud, .Assets, .Gen]` (`0xb9`, zero `.WorldRead` and zero `.WorldWrite`) and `hooks: 0x00001f400000030f`.
  - `perf_terrain` (`.Client`, `caps: [.Render]`): `.Init`, `.Shutdown`, `.ConfigReload`, `.ClientTick`, `.VesselTerrainRebuild` (bit 40), and `.VesselTerrainDraw` (bit 41), without per-frame `.FrameBegin` or server-only `.ChunkUnload`.
  - `entitycull` (`.Client`, `caps: [.Render]`): `.Init`, `.Shutdown`, `.ConfigReload`, and `.VesselEntityCull` (bit 42), with no `.WorldRead`, `.WorldWrite`, `.BlockPlace`/`.BlockBreak`/`.ChunkLoad`/`.ChunkUnload`, or `.FrameBegin`.
  - `hudcache` (`.Client`, `caps: [.Render, .Hud]`): `.Init`, `.Shutdown`, `.ConfigReload`, `.Resize`, and `.VesselHudCache` (bit 43), without `.Hud2d` and with legacy `gl_api` and `gpu` dependencies removed.
  - `perf_batch` (`.Client`, `caps: [.Render, .Hud]`): `.Init`, `.Shutdown`, `.ConfigReload`, `.Resize`, and `.VesselStateDedup` (bit 44), without `.FrameBegin`, `.Hud2d`, or `.FrameEnd`.
  - `badopt` (`.Client`, `caps: [.Render]`): `.Init`, `.Shutdown`, `.ClientTick`, and `.ConfigReload` for dirty tracking (no `.FrameBegin`).
  - `dynamicfps` (`.Client`, `caps: [.Render, .Input]`): `.Init`, `.Shutdown`, `.ClientTick`, `.Input`, and `.ConfigReload` (no `.FrameBegin`), and stays disabled when headless (`marrow.headless` / `host.headless`). On 26.4.1, `dynamicfps` does not limit the frame rate yet: it works out a limit, but Marrow has no call to apply it.
  - `perf_startup` (`.Both`, `caps: [.Assets]`): `.Init`, `.Shutdown`, and `.ConfigReload`. Drops the archived `MCPT1` toggle table (`mcpt.blood`) and keeps location interning, dynamic model caching, and lazy asset indexing.
  - `c2me` (`.Both`, `caps: [.Gen]`): `.Init`, `.Shutdown`, `.ServerTick`, and `.ConfigReload`. Omits `.ChunkGen` from `marrow.blood` because `.ChunkGen` is `SimHost`-only on Minecraft 26.4.1 (not dispatched by the live host); its pure-Blood scheduler, lock-striping helpers, and unit tests remain intact.
  - `ferrite` (`.Both`, `caps: []`): `.Init`, `.Shutdown`, and `.ConfigReload` for AOT JVM contract metadata, mixed-radix math, and savings telemetry.
  - `perf_sim` (`.Both`, `caps: []`): `.Init`, `.Shutdown`, `.ConfigReload`, and `.ServerTick` for simulation fast paths (collision, shapes, POI, throttling, and tick wheel).
  - `vessel` (`.Both`, `Pack`, `caps: []`, `hooks: []`): umbrella pack declaring all ten feature modules in `deps`.
- `optional/flight_prefetch/` holds an opt-in, default-off server-side module (`flight-prefetch`, `.Server`, `sdk: "^0.3.12"`, `caps: [.WorldRead, .WorldWrite]`) that prefetches a bounded strip of expiring, non-ticking `WorldWrite.chunk_ticket` leases ahead of sustained flight when `vessel.flight_prefetch=true` (or `flight_prefetch.enabled=true`). It stays outside `mods/` so stock `vessel.clot` keeps `caps: 0xb9` with zero `.WorldRead` and zero `.WorldWrite`. Matched live Minecraft 26.4.1 off/on flight benchmarks are pending.
- `java/` holds the legacy Java performance suite moved out of Marrow's host, with its tests. It does not build here, because it references retired host classes.
- `bench/ab_parity.json` holds the compact `marrow.ab_receipt/2` summary of the measured Minecraft 26.4.1 4-device benchmarks.

The full history from Marrow, 139 commits, is on the branch [`marrow-history`](https://github.com/MarrowMC/vessel/tree/marrow-history).

Still in Marrow: the `Renderpearl` / `MRHI` renderer and host hooks (`Mc264Hooks`, `Mc264RenderAccelHooks`, `Mc264TerrainHooks`, `Mc264SceneHooks`, `Mc264LightAccelHooks`, `Mc264WorldgenAccelHooks`, `Mc264FeatureAccelHooks`, `Mc264NetSyncAccelHooks`, and `Mc264StorageAccelHooks`).

### Host-side accelerators (Marrow `v0.3.23+`, `v0.3.26+`, and `#4142`)

When Vessel is installed locally (never from a server-pushed packsync `.clot`), Marrow detects `vessel` (or the owning module) in the local baseline `.clot` mod table and activates its paired host-side accelerators automatically before `ServerLevel` creation on both integrated and dedicated servers:

- **Marrow `v0.3.23+`:** `LightAccel` (`vessel` or `perf-sim`) and `WorldgenAccel` (`vessel` or `c2me`).
- **Marrow `v0.3.26+` (`MarrowMC/marrow#3985`):** Single-threaded `FeatureAccel` (`vessel` or `c2me`) and `NetSyncAccel` (`vessel` or `perf-sim`). Parallel feature placement (`features_parallel` / `-Dmarrow.accel.features.parallel`) remains strictly opt-in and default-off.
- **Marrow `#4142`:** `StorageAccel` (`vessel` or `c2me`) for Anvil region-file I/O (`deflate1`/`lz4` compression, skip-empty reads, batched headers, skip-clean-force).

This uses zero primary `HostAbi` hook bits and keeps stock `vessel.clot` at `caps: 0xb9` and `hooks: 0x00001f400000030f`. On older Marrow releases, newer config keys are ignored cleanly and those accelerators remain manual-flag-only.

- **Profiles:** Enabled by default in `safe`/`safe_mode`, `balanced`, `low_memory`, `full`, `max`/`max_fps`/`ultra`, and `custom`. Disabled when `vessel.enabled=false` or `vessel.profile` is `off` or `vanilla_parity`.
- **Per-module toggles:** `vessel.light_accel` (alias `light_accel.enabled`), `vessel.worldgen_accel` (alias `worldgen_accel.enabled`), `vessel.feature_accel` (alias `feature_accel.enabled`), `vessel.net_sync_accel` (alias `net_sync_accel.enabled`), and `vessel.storage_accel` (alias `storage_accel.enabled`), via `-Dmarrow.vessel.<key>=false` or `vessel.bcfg` (`light_accel`, `worldgen_accel`, `feature_accel`, `net_sync_accel`, `storage_accel`). Canonical `vessel.*` keys take precedence over `*.enabled` aliases.
- **Explicit JVM opt-out:** `-Dmarrow.accel.light=false`, `-Dmarrow.accel.worldgen=false`, `-Dmarrow.accel.features=false`, `-Dmarrow.accel.net_sync=false`, and `-Dmarrow.accel.storage=false` keep each accelerator off even when Vessel is mounted (or `-Dmarrow.accel.force=true` is set). Bare Marrow without Vessel stays strictly off unless the matching `-Dmarrow.accel.<name>=true` flag or `-Dmarrow.accel.force=true` is passed.

### In-game config screen & persisted startup knobs (`vessel.bcfg`)

Vessel declares `has_config_screen: true` with a pure `config_schema()` so players can configure Vessel directly from Marrow's built-in **Mods -> Configure** screen with zero extra capabilities (`caps: 0xb9` and `hooks: 0x00001f400000030f` unchanged). Edits persist to `<gameDir>/config/vessel.bcfg`.

When paired with Marrow's premain `vessel.bcfg` bridge (`MarrowMC/marrow#4105` + `#4142`, loaded only when a local umbrella `vessel` `.clot` is installed, never for bare Marrow, standalone `c2me`/`perf-sim`, or server-pushed packsync), the following opt-in startup knobs apply automatically on the next restart without manual JVM flags (with strict precedence **`explicit -Dmarrow.* JVM property > vessel.bcfg > default`**, and full bypass on `vessel.enabled=false` or `vessel.profile=off|vanilla_parity`):

- `max_render_distance` (`32..125`, default `32`): lifts the real render-distance slider ceiling (`-Dmarrow.max_render_distance`).
- `compress_dormant` (`bool`, default `false`): Ring 1 dormant chunk `BitStorage` compression (`-Dmarrow.accel.worldgen.compress_dormant`).
- `cold_spill` (`bool`, default `false`): Ring 2 whole-chunk NVMe mmap cold spill (`-Dmarrow.accel.worldgen.cold_spill`).
- `cold_spill_unload` (`bool`, default `false`): `MADV_DONTNEED` RSS release on sealed cold slabs (`-Dmarrow.accel.worldgen.cold_spill.unload`).
- `light_residency` (`off|uniform|ram|mmap|mmap_col`, default `off`): compact lighting residency (`-Dmarrow.accel.light.residency`).
- `local_max_chunks_per_tick` (`64..512`, default `64`): integrated-server chunk-send burst cap (`-Dmarrow.accel.net_sync.local_max_chunks_per_tick`).
- `features_parallel` (`bool`, default `false`): opt-in parallel `ChunkStatus.FEATURES` placement (`-Dmarrow.accel.features.parallel`).
- `storage_compression` (`auto|deflate1..deflate9|lz4|vanilla`, default `auto`): host Anvil chunk compression mode (`-Dmarrow.storage.compression`).

## Build and test

You need a Marrow checkout next to this one and its `marrow` command on your path.

```sh
marrow test mods/perf_terrain --sdk ../marrow
MARROW_SDK=../marrow marrow fuse --compile --release --opt=2 mods --mc 26.4.1 -o vessel.clot
# Optional, default-off server-side flight prefetcher (requires .WorldRead and .WorldWrite):
MARROW_SDK=../marrow marrow fuse --compile --release --opt=2 optional/flight_prefetch --mc 26.4.1 -o flight-prefetch.clot
```

## License

MIT. `ferrite`, `dynamicfps`, `badopt` and `c2me` are unofficial ports of MIT mods. Each keeps its notice in `THIRD_PARTY_NOTICES.md`.
