# Changelog

What changed in Vessel, newest first.

## 2026-12-29 v0.0.3

### Highlights

- **Hyphenated module IDs for Marrow `0.3.23+`**: Ships the hyphenated module IDs (`perf-batch`, `perf-sim`, `perf-startup`, `perf-terrain`) and Blood `0.0.24+` compatibility fixes from [#15](https://github.com/MarrowMC/vessel/pull/15) in a published `.marrow` source archive, verified with Marrow `v0.3.23` and Blood `0.0.26`. The immutable `v0.0.2` archive predates Marrow's `[a-z][a-z0-9-]{1,62}` mod-ID rule; use `v0.0.3+` on Marrow `0.3.23+`. ([#15](https://github.com/MarrowMC/vessel/pull/15), [#32](https://github.com/MarrowMC/vessel/issues/32))
- **Host-side `LightAccel` and `WorldgenAccel` toggles**: Adds `vessel.light_accel` (alias `light_accel.enabled`) and `vessel.worldgen_accel` (alias `worldgen_accel.enabled`) config toggles for Marrow `v0.3.23+` while keeping stock `vessel.clot` at `caps: 0xb9` (`Render`, `Input`, `Hud`, `Assets`, `Gen`). ([#31](https://github.com/MarrowMC/vessel/pull/31))
- **Dedicated-server startup, culling, and simulation fixes**: Skips `hudcache` initialization on dedicated servers, prevents stale async DDA and column-unload races in `entitycull`, skips empty `ShapeGrid` slices/rows/words in `perf_sim`, and aligns deferred throttled ticks to the next eligible chunk phase. ([#16](https://github.com/MarrowMC/vessel/pull/16), [#21](https://github.com/MarrowMC/vessel/pull/21), [#22](https://github.com/MarrowMC/vessel/pull/22), [#23](https://github.com/MarrowMC/vessel/pull/23), [#25](https://github.com/MarrowMC/vessel/pull/25))

### Improvements

- Add `vessel.light_accel` and `vessel.worldgen_accel` toggles (with `light_accel.enabled` and `worldgen_accel.enabled` aliases, respecting `vessel.enabled` and `vessel.profile`) for Marrow `v0.3.23+` host-side lighting and worldgen acceleration. Thanks [@FloorIsGround](https://github.com/FloorIsGround) for [#30](https://github.com/MarrowMC/vessel/issues/30). ([#31](https://github.com/MarrowMC/vessel/pull/31))
- Add the opt-in, default-off server-side `flight-prefetch` module under `optional/flight_prefetch/` (kept outside `mods/` and the default `vessel.marrow` pack so stock `vessel.clot` stays at `caps: 0xb9`). Thanks [@G9Pedro](https://github.com/G9Pedro) for [#26](https://github.com/MarrowMC/vessel/issues/26). ([#29](https://github.com/MarrowMC/vessel/pull/29))
- Skip empty `ShapeGrid` slices, rows, and words in `perf_sim` `collect_hits`. Thanks [@G9Pedro](https://github.com/G9Pedro) for [#20](https://github.com/MarrowMC/vessel/issues/20). ([#23](https://github.com/MarrowMC/vessel/pull/23))
- Update module manifest IDs to hyphenated names (`perf-batch`, `perf-sim`, `perf-startup`, `perf-terrain`) and fix compatibility with Blood `0.0.24+`. ([#15](https://github.com/MarrowMC/vessel/pull/15))
- Publish Minecraft `26.4.1` 4-device benchmark receipts and summary tables in `README.md` and `bench/ab_parity.json`. ([#14](https://github.com/MarrowMC/vessel/pull/14))

### Bug fixes

- Skip `hudcache` initialization on dedicated servers so Vessel can start cleanly. Thanks [@otDan](https://github.com/otDan). ([#16](https://github.com/MarrowMC/vessel/pull/16))
- Ignore older-tick async DDA results in the same context in `entitycull`. Thanks [@G9Pedro](https://github.com/G9Pedro) for [#18](https://github.com/MarrowMC/vessel/issues/18). ([#21](https://github.com/MarrowMC/vessel/pull/21))
- Enforce the per-section generation guard on column unload in `entitycull`. Thanks [@G9Pedro](https://github.com/G9Pedro) for [#19](https://github.com/MarrowMC/vessel/issues/19). ([#22](https://github.com/MarrowMC/vessel/pull/22))
- Align deferred throttled ticks to the next eligible chunk phase in `perf_sim`. Thanks [@G9Pedro](https://github.com/G9Pedro) for [#24](https://github.com/MarrowMC/vessel/issues/24). ([#25](https://github.com/MarrowMC/vessel/pull/25))
- Bump all module manifests and version constants to `0.0.3` and document that `v0.0.2` predates Marrow's hyphenated mod-ID rule. Thanks [@G9Pedro](https://github.com/G9Pedro) for [#32](https://github.com/MarrowMC/vessel/issues/32).

**Full Changelog**: https://github.com/MarrowMC/vessel/compare/v0.0.2...v0.0.3
