# Terrain

Computes the terrain of Minecraft 26.4.1's chunk generation in Blood, bit for bit like the game: base blocks, aquifers, ore veins, biomes, material rules, carvers and height maps. It reads the dimension from the data pack, so it is not tied to the Overworld.

It also lights finished regions (`src/light.blood`), places features (`src/feature.blood`) and builds structures (`src/structures`). What it does not know itself, such as fossils, the game does in its world. What features need, and the order chunks are decorated in, is in `life/README.md`.

## Calls

`src/terrain.blood` is the package, `src/abi.blood` the same calls for a host in another language.

| Call | Gives |
|---|---|
| `compile` | A program for one dimension and seed, or the reason why it is refused |
| `worker` | The memory of one thread. Many threads may ask at the same moment |
| `blocks` | One byte per block of a chunk: air, solid, fluid, lava or ore, plus a mark for fluids that must flow |
| `biomes` | One number per 4 x 4 x 4 blocks |
| `zoom` | For every block, which of the eight biome cells around it counts |
| `dug` | What fills a solid block if a cave is dug there. Only for the last chunk of `blocks` on that worker |
| `states` | The block states of a level by number, or the reason why the next call is refused for this dimension |
| `surface` | Finishes the last chunk of `blocks` in place: material rules, caves and canyons, and four height maps |

Keep one worker per thread. A tie between two biomes goes to the one the thread found last, in the game as well.

## Structures

`src/structures` finds villages, mineshafts, portals and all the others for a whole area of chunks at once, before any chunk exists. It asks the noise stage for biomes first, and for heights only where something may stand. `abi.blood` in that folder is the way in for a host.

| Call | Gives |
|---|---|
| `vessel_terrain_shelf_make`, `_open`, `_close` | All templates and what building must know about block states, once for all dimensions |
| `vessel_terrain_structures` | The structures of a pack for one dimension, or the reason why they are refused |
| `vessel_terrain_mason` | The memory of one thread for one world |
| `vessel_terrain_area` | Finds all that is built in up to 104 x 104 chunks. Returns how many questions stay open |
| `vessel_terrain_asks` | These questions: a set and a chunk whose start only the game can lay out |
| `vessel_terrain_answer` | Takes the game's answer: the start as the game saves it. From then on it is like all others |
| `vessel_terrain_chunk` | What the game saves under `structures` in a chunk: `starts` and `References`, as binary tags |
| `vessel_terrain_beard` | The shaping of the ground for `blocks`, as floats |
| `vessel_terrain_build` | Builds the structures of one step of decoration in the world of the features, or says which one the game must build next |
| `vessel_terrain_works` | Then: contents of chests with their loot seeds, and entities |

A thread keeps the starts of 128 x 128 chunks, because neighbouring areas share their borders.

**Laid out by the game.** The rooms of fortresses, strongholds, end cities and mansions are lists in the game's code, which have no place here. The engine only finds out whether one can stand in a chunk: the grid, the biome, the height. If so, `asks` names the set and the chunk, and `handover/StartMaker.java` lets the game lay it out. The engine takes the pieces from what the game saves, and so knows references and ground shaping. A structure of a mod that uses something unknown goes the same way. It costs 2 ms for a fortress or a stronghold, 12 ms for an end city and 31 ms for a mansion, once for all threads.

**One at a time.** Fortresses, strongholds and end cities count in fields that all threads of the game share. Made at the same moment, some come out wrong. `StartMaker` lets those of one kind wait for each other, and nobody else. A host that lets the game make starts beside the engine must send them through `StartMaker.alone`, too.

**Read from the running game.** Names of the templates of wrecks, ruins, portals and fossils, the places of small ruins around a large one and the loot of wrecks are in no data pack. `handover/GameLists.java` reads them when a level opens. If one is not where it was, the game lays out what needs it.

**Ready in no time.** To read all templates takes the game seconds, and to ask about every block state another one. Both depend on files alone, so `handover/Shelf.java` does it once and keeps two files, whose names change with the jars, the data packs, the block states and the tags. `proof/Ready.java` measures what is left before the first chunk: 0.13 s for one dimension, 0.15 s for three (median of 11 fresh processes on a busy machine, the slowest 0.21 and 0.22). The first time takes 4.5 s, and 30 s more if nobody has asked for the answers of the blocks yet (`life/Asked.java`). A host does that in the background and lets the game build structures meanwhile.

**Who builds.** The engine builds what is common: jigsaw structures, mineshafts, shipwrecks, ocean ruins and nether fossils. Everything else is rare, and its rooms are the game's own work, which has no place in this repository: fortresses, strongholds, monuments, temples, huts, igloos, portals, end cities, mansions, buried treasure, and parts with a feature or a drowned in them. There `handover/Decorator.java` lets the game's own code work in the engine's world, for exactly that chunk and in the right place of the order. `Decorator.decorate` is the one call for a chunk, structures and features; the host does not learn who did what. A structure or a feature of a mod works the same way, unless it looks into sections of chunks: then the call says false and the game decorates that chunk.

**Where the game itself is not certain.** Two things differ between two runs of the plain game, and here they do not: the order in which the ground shaping of two different structures is added up (last bit of a float), and fortresses, strongholds and end cities that are built by two threads at the same moment.

## Surface and regions

Ask `surface` for the chunks of a square of 32 x 32 one after the other. The carvers are walked for a whole square, and a worker keeps one. A host whose threads take chunks in no order asks for the marks of a square with `carve`, shares them, and calls `finish` instead of `surface`; else every thread walks every square again and again.

`src/region.blood` makes many chunks at once on its own threads, from the seed to packed chunks with light. The head of that file is the contract for every step after the terrain: how blocks, heights and biomes lie in memory, and what happens at the rim.

## Block states

After `surface` every byte is the place of the block's state in the list from `states`, plus 128 where the game must ask a fluid to flow. The list starts with air, an empty place, the dimension's fluid and lava, so the codes of `blocks` stay valid; then come empty places for the ore codes, then the states of the rules in the order in which they are read. Terrain needs fewer than 127 states. A later step with more states, such as features, widens the bytes with a table of its own numbers.

The host tells `surface` one byte per state: which height maps count it (bits 0 to 3), whether it holds a fluid (bit 4), and whether carvers leave it alone (bit 5).

## What comes from the game

No list, limit, seed or shape of the game is written down here. What a data pack holds comes from the data pack. What the game has only in its code is read from the running game when a level opens: `proof/Facts.java` collects it, it travels under `facts` in the document, and `src/facts.blood` hands it out. If a fact is missing or looks different, the engine refuses what needs it, by name.

Icebergs, ice spikes, blue ice, corals (tree and claw), huge fungi, lakes, monster rooms, block piles, boulders, the columns of dripstone clusters, forking, dark oak and fancy trunks, the walks of tunnels and canyons, and in the surface step the pillars of eroded badlands and the ice of frozen oceans are made from descriptions in words, by writers who had not been shown the game's code. The proofs compare them like all else.

## Proof

```sh
JAVA_HOME=<JDK 25> python3 terrain/prove.py <Prism Launcher folder> [short | full] [NAME]
```

`short` asks every proof for a little, `full` for all that is said here; NAME runs only the checks that have it in their name.

It builds the engine and compares it with the classes of your own 26.4.1 jar: every registered density function, every block and biome of 1,400 chunks (seven worlds, four seeds, both signs, up to 30 million blocks out), every block, flow mark and height of 1,200 chunks after the rules and again after the carvers (eight worlds, three seeds), and eight threads that start together. One of the eight worlds has a made-up rule tree with everything the game can read, and made-up carvers. A third of the chunks have their real biomes, a third a single one, and a third a patchwork of all.

It lights made-up worlds and 3,072 chunks of a real server, decorates whole regions of the Overworld with the engine alone and with the game, around every biome of three seeds (7,721 chunks), places each feature a second time beside a real server and in made-up ground, and shows that the game's features depend on the seed and the order of chunks alone. No game data is kept. For the Nether and the End it decorates whole regions of two seeds, 6,000 chunks, with the engine alone and with the game. `life/breaks.py` breaks light, features, trees and structures on purpose to see that the proofs notice; `full` ends with it. The game is changed in one point, see "The last bit of a sine" in `life/README.md`.

For structures it compares every start, piece, reference and shaped block of ground of 20,172 chunks per dimension and seed, for three seeds, then 60 places of every set all over the world. It does so once more on less ground with every start laid out by the game, and lets many threads make the same starts at the same moment. Then it builds some of every set beside the real server, on ground with caves and surface, and compares blocks, height maps, updates, chests with their seeds, and entities.

The engine leaves out corners that cannot matter. Two of the limits it relies on, how large a noise gets and how far it bends between samples, are too wide for the proof to notice a small mistake in them. `blood test` checks them on noise alone.

Every try to make it faster is in the `perf-ledger` files, also the rejected ones.

`demo/` puts the engine into a real server, chunk by chunk and in whole regions; `demo/README.md` says how, and what is missing to ship either.

## Refused

The caller must use the game's own code for a dimension that is refused. The reason comes back as text.

- `log` and most `pow` functions: Java does not promise their last bit.
- Unknown function types, noises, tilings, distance metrics, scaling modes and biome sources.
- Default fluids with properties, and more than 39 ore vein rules.
- Some layouts where the game's answer depends on the order of its questions: caches below a scaling step, structures inside aquifers or ore veins.
- For `surface` alone, so that `blocks` still works: unknown types of rules, conditions, carvers and temperature modifiers; `clamped_normal`, `clamped` and `weighted_list` number providers and carver tags; biomes of one dimension with different carvers; more than 126 block states.
- `surface` returns 0 for a single chunk if two ore vein rules claim the same block.

The host must also use the game's code for chunks that blend with old terrain or are upgraded from an old version. The engine cannot see those.

## What a host has to provide

- When a level is created: noise settings and the density, noise and material registries as JSON, the seed, the heights and the biome points. For `surface` also the condition, carver and biome registries and the biome names by number.
- For structures: a shelf and one binary tag for each dimension. `handover/Shelf.java` makes both with the game's own codecs; `Pack.read` and `Stock.read` describe them.
- For each chunk: the shaping around structures as floats, if there is any. For `surface` the biomes of the chunk and one cell around it.
- Places to hand over the results. `demo/Agent.java` lists the methods the demonstration patches.
