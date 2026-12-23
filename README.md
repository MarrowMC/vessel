# Vessel

The performance mod for [Marrow](https://github.com/MarrowMC/marrow), for Minecraft 1.7.10, 1.21.1 and 26.1.2. All performance work for Marrow lives here.

**Status: moved, not finished.** This is the code as it was in Marrow, so that Marrow can be only the core. It will be rebuilt piece by piece.

## What is here

- `mods/` holds eleven Blood mods: ten features and `vessel`, the pack that bundles them. Today only `perf_terrain` changes anything in the game: it switches on Marrow's native terrain renderer. The other nine compute values that nothing reads yet.
- `java/` holds the Java performance suite from Marrow's host, with its tests. It does not build here, because it needs Marrow's host classes. It was off by default, and about three quarters of it was never reached in a running game.
- `docs/parity-plan.md` is the original plan for matching other performance mods, `bench/ab_parity.json` its result table, still empty.

The full history from Marrow, 139 commits, is on the branch [`marrow-history`](https://github.com/MarrowMC/vessel/tree/marrow-history).

Still in Marrow: the native terrain renderer, because shaders draw through it, and the class patches that are on by default in every pack.

## Build and test

You need a Marrow checkout next to this one and its `marrow` command on your path.

```sh
marrow test mods/perf_terrain --sdk ../marrow
marrow fuse --compile mods/perf_terrain --mc 26.1.2 -o perf_terrain.clot
```

## License

MIT. `ferrite`, `dynamicfps`, `badopt` and `c2me` are unofficial ports of MIT mods. Each keeps its notice in `THIRD_PARTY_NOTICES.md`.
