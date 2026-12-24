# Vessel

The performance mod for [Marrow](https://github.com/MarrowMC/marrow), for Minecraft 26.4.1. All performance work for Marrow lives here.

**Status: early preview, 26.4.1 `Renderpearl` wiring in progress.** Benchmark numbers are pending full multi-device measurement (`bench/ab_parity.json`).

## What is here

- `mods/` holds eleven Blood mods: ten features and `vessel`, the umbrella pack that bundles them.
  - `perf_terrain` subscribes to `.VesselTerrainRebuild` (bit 40) and `.VesselTerrainDraw` (bit 41), without per-frame `.FrameBegin` or server-only `.ChunkUnload`.
  - `entitycull` subscribes to `.VesselEntityCull` (bit 42) with `caps: [.Render]` (no `.WorldRead`, no `.WorldWrite`, no `.BlockPlace`/`.BlockBreak`/`.ChunkLoad`/`.ChunkUnload`, no `.FrameBegin`).
  - `hudcache` subscribes to `.VesselHudCache` (bit 43) without `.Hud2d` and with legacy `gl_api` and `gpu` dependencies removed.
  - `perf_batch` subscribes to `.VesselStateDedup` (bit 44) without `.FrameBegin`, `.Hud2d`, or `.FrameEnd`.
  - `badopt` runs dirty tracking on `.ClientTick` and `.ConfigReload` (no `.FrameBegin`).
  - `dynamicfps` runs on `.ClientTick` and `.Input` (no `.FrameBegin`) and stays disabled when headless (`marrow.headless` / `host.headless`). On 26.4.1, `dynamicfps` does not limit the frame rate yet: it works out a limit, but Marrow has no call to apply it.
  - `perf_startup` drops the archived `MCPT1` toggle table (`mcpt.blood`) and keeps location interning, dynamic model caching, and lazy asset indexing.
  - `c2me` omits `.ChunkGen` from `marrow.blood` because `.ChunkGen` is `SimHost`-only on Minecraft 26.4.1 (not dispatched by the live host). Its pure-Blood scheduler, lock-striping helpers, and unit tests remain intact.
  - `ferrite` and `perf_sim` keep their lifecycle and simulation modules.
- `java/` holds the legacy Java performance suite moved out of Marrow's host, with its tests. It does not build here, because it references retired host classes.
- `bench/ab_parity.json` holds the parity result table (pending live benchmarks).

The full history from Marrow, 139 commits, is on the branch [`marrow-history`](https://github.com/MarrowMC/vessel/tree/marrow-history).

Still in Marrow: the `Renderpearl` / `MRHI` renderer and generic host hooks (`Mc264Hooks` and `Mc264SceneHooks`).

## Build and test

You need a Marrow checkout next to this one and its `marrow` command on your path.

```sh
marrow test mods/perf_terrain --sdk ../marrow
MARROW_SDK=../marrow marrow fuse --compile --release --opt=2 mods --mc 26.4.1 -o vessel.clot
```

## License

MIT. `ferrite`, `dynamicfps`, `badopt` and `c2me` are unofficial ports of MIT mods. Each keeps its notice in `THIRD_PARTY_NOTICES.md`.