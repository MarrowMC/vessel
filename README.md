# Vessel

The performance mod for [Marrow](https://github.com/MarrowMC/marrow), for Minecraft 26.4.1. All performance work for Marrow lives here.

**Status: early preview, no live speedup on 26.4.1 yet.** This is the code as it was moved out of Marrow so Marrow can stay core-only. It is being rebuilt piece by piece for `Renderpearl` / `MRHI`.

## What is here

- `mods/` holds eleven Blood mods: ten features and `vessel`, the pack that bundles them. On Minecraft 26.4.1 none of them deliver a live speedup yet: the legacy OpenGL terrain pipeline is retired, and the hooks needed by `perf_terrain` (`.VesselTerrainRebuild`, `.VesselTerrainDraw`, `.ChunkUnload`), `entitycull` (`.ChunkLoad`, `.ChunkUnload`), and `c2me` (`.ChunkGen`) are currently `SimHost`-only (not dispatched by the 26.4.1 host).
- `java/` holds the Java performance suite from Marrow's host, with its tests. It does not build here, because it needs Marrow's host classes. It was off by default, and about three quarters of it was never reached in a running game.
- `bench/ab_parity.json` holds the parity result table (still empty).

The full history from Marrow, 139 commits, is on the branch [`marrow-history`](https://github.com/MarrowMC/vessel/tree/marrow-history).

Still in Marrow: the `Renderpearl` / `MRHI` renderer and `Mc264Hooks` host hooks.

## Build and test

You need a Marrow checkout next to this one and its `marrow` command on your path.

```sh
marrow test mods/perf_terrain --sdk ../marrow
MARROW_SDK=../marrow marrow fuse --compile mods/perf_terrain --mc 26.4.1 -o perf_terrain.clot
```

## License

MIT. `ferrite`, `dynamicfps`, `badopt` and `c2me` are unofficial ports of MIT mods. Each keeps its notice in `THIRD_PARTY_NOTICES.md`.
