# Features and light: what the game does, and what we do

Minecraft 26.4.1, a real server in this process (`Rig.java`), frozen, so that no block changes after generation. All numbers from a busy machine.

## Is the result decided by the seed? No

The same seed and the same requests, asked for twice, 1,156 chunks per dimension:

| | Seed 7, chunks that differ | Blocks | Seed 90210, chunks | Blocks |
|---|---|---|---|---|
| Overworld | 74% | 0.07% | 90% | 0.36% |
| Nether | 56% | 0.9% | 60% | 0.26% |
| End | 0.3% | 215 blocks | 0 | 0 |

Other request orders, one thread or three, and one chunk after another differ just as much. What differs is stone blobs, kelp and seagrass, leaves, cave vines and leaf litter, in the Nether basalt columns and huge fungi.

**Why.** Features read and change the 3 x 3 chunks around them. Which neighbour is decorated first is decided by the timing of threads. The game decorates one chunk at a time (0 of 3,858 began before another had ended), but in an order that is different every time.

**What does decide it.** `Replay.java` decorates the same undecorated chunks again with the game's own step:

- the order the server had used gives the server's blocks: 0 differences in 900 chunks of each dimension and in 196 of another seed;
- so the result is a function of the seed and the order, and only of the order between chunks at most two apart;
- one thing more: structures of one kind are built in the order of a hash set. Saving and loading an undecorated chunk can change that order (mineshafts, 1 of 900 and 6 of 196 chunks).

**"Equal to vanilla" can only mean: equal to vanilla in one order it allows.** We fix that order:

every chunk has a turn by its place in a square of 4 x 4, all chunks of turn 0 come first, then those of turn 1, and so on. The turns are written down once, in `src/plan.blood`; the proofs ask the engine for them (`proof/Turns.java`).

**The order changed on 2026-12-24**, from squares of 3 x 3 to 4 x 4. Worlds made before differ from worlds made since: the same seed gives other trees and ores where chunks meet. It must not change again once anybody plays with it.

**Why threads change nothing then.** Two chunks of one turn are at least four apart, so their 3 x 3 chunks have no chunk in common. Each reads and writes only there, and draws its random numbers from the seed and its own place. So the two can be done in any order or at once. Proven too: other orders inside a turn change 0 blocks (900 chunks, three dimensions, two seeds).
- The engine must refuse to read outside the 3 x 3. The game allows it with a warning; no case was seen.
- Pieces of structures remember things between chunks. Two chunks of one turn meet only in a piece longer than 32 blocks; the structures lane has to look at those.

**Price.** A decoration waits for 22 others on average, none more than 5 chunks away. With 3 x 3 turns it was 94, up to 8 away, and row by row it is 17. A region needs such a rim, or keeps the half decorated rim of its neighbours. `perf-ledger-region.md` tells how the order was found.

## Inventory

4,000 chunks per dimension in 40 places, one seed. `Inventory.java` prints all types with runs per chunk and share. Watching costs time and slows small parts more than large ones, so read shares as rough.

| In the data pack | Types | Met in the runs |
|---|---|---|
| Placed features | 299 | 268 |
| Feature types | 57 | 49 |
| Placement steps | 17 | 15 |
| Block tests | 15 | 14 |
| Block state providers | 9 | 8 |
| Trunks, foliage, tree decorators, roots | 10, 12, 11, 1 | 9, 12, 10, 0 |
| Structures | 52 of 16 types | 15 types |

| Types that cover | 80% | 90% | 99% | all that ran |
|---|---|---|---|---|
| Overworld | 16 | 27 | 71 | 129 |
| Nether | 10 | 13 | 23 | 58 |
| End | 2 | 3 | 5 | 11 |
| All three | 26 | 39 | 84 | 157 |

Most expensive, share of the time in types: Overworld ores 23%, tests for block tags 7%, `environment_scan` 6%, geodes 6%, trees 6% (9% with leaves and decorators), sculk 6%, pool pieces of structures 4%. Nether blobs 16%, basalt columns 13%, `count_on_every_layer` 11%, tags 9%, fossils 8%. End chorus plants 73%.

Decorating takes 6.5 ms per Overworld chunk (the middle one 3.9), 2.8 in the Nether (0.5), 0.12 in the End.

**What reads more than blocks and heights**

| | Which |
|---|---|
| Light | `freeze_top_layer` and lakes ask for block light, which is always 0: no chunk is lit before its neighbours have their features |
| Fluids | springs, lakes, geodes, sculk, crevasses, root systems, speleothem clusters, simple blocks, the fluid test. Some start fluids |
| Survival rules of plants | simple blocks, bamboo, root systems, `would_survive` (63 uses): asked from the game |
| Faces and shapes of blocks | sculk, vegetation patches, block piles, fallen trees, `has_sturdy_face` |
| Biomes | the biome filter, freezing, lakes |
| Template files | fossils, the template feature, all jigsaw structures |
| Block entities, loot seeds, mobs | monster rooms, bonus chest, end gateway, bee nests, end spikes, structures |
| Neighbour updates | trees: leaf distance and edges |

## Structures

Another lane builds them. What was seen here:
- **Seed alone:** in which chunks one may start. **Seed and biome:** whether it does, for strongholds, fortresses, monuments and mineshafts, and their pieces.
- **Terrain heights too:** villages and other pools set on the ground, temples, huts, igloos, shipwrecks, ruined portals, ocean ruins, treasure, end cities, mansions, nether fossils.
- **Templates too:** all pools, igloos, ocean ruins, shipwrecks, portals, end cities, mansions, fossils. **Code only:** mineshafts, strongholds, fortresses, monuments, temples, huts, treasure.
- **Time per chunk while watched:** deciding and assembling 3.4 ms in the Overworld with the loading of templates in it, 0.8 in the Nether, 0.02 in the End. Placing 0.75 ms and 0.29 ms.

## What exists

- **Light** (`src/light.blood`): done. See `perf-ledger-life.md` for the speed.
- **Features** (`src/feature.blood`): all placement steps, block tests and number providers, and every feature type but `template` and `fossil`. 193 of 197 placed features of the Overworld and all of the other two dimensions. Everything else is refused by name.
- **Trees** (`src/tree_*.blood`): all 45 trees, 6 fallen trees and 2 huge mushrooms of the data pack, with every trunk, leaf shape, decorator, size and root. `TreeProof.java` grows each beside the game on six kinds of land, and asks all blocks that a tree may touch what they answer to a new neighbour. Speed: `perf-ledger-trees.md`.

**What decides trees, found out with them**
- Logs and leaves are Java hash sets. Decorators see them by height, and at one height in the order of the hash table. `tree_grove.blood` computes that order. `java_set.blood` follows the table through every growth and through buckets that become trees; vegetation patches use it, too.
- Leaves within six blocks of the logs get their distance, those of other trees in the same box too. All leaves on the surface are scheduled for an update, in a fixed order over the faces.
- Blocks beside a tree answer: plants fall, vines let go, water starts to flow. The engine has no rule for any of them, see below. A tree beside a block without an answer strays: walls, doors, redstone wire, note blocks, fire and chorus plants. Mushrooms, torches and lanterns on bamboo or dripstone stray too, because the shape of those depends on the place.
- Pale moss carpets and cut cave vines draw from a second stream of the chunk, `World.loose`.
- A chunk being made forgets how long a scheduled update should wait.

The game stores wrong light itself in about 1% of new chunks: it lights a chunk while features of neighbours can still change it. A chunk lit after its neighbours are done has 0 differences from ours. Compare with a clean relight or with `LightProof`, not with any server.

## The last bit of a sine

`Math.sin` may round its last bit as the processor likes, `StrictMath.sin` may not. On this ARM machine they differ for 11% of the angles an ore can draw. The game calls `Math.sin`, so **the game itself does not make quite the same world on every machine**. We give the answer of `StrictMath` everywhere: one seed, one world. What that means against an unchanged game, on this machine:

| Unchanged game against the engine | Tried | Blocks differ in |
|---|---|---|
| Whole chunks of 53 biomes, two seeds, without structures | 5,086 chunks | 0 |
| Whole chunks of two frozen oceans | 959 chunks | 0 |
| Ores in made-up ground, eight times as many as usual | 27,328 runs | 0 |
| Icebergs in made-up ground, eight tries a run | 1,400 runs | 243 runs, 331,430 blocks |

- An ore ends 1e-15 blocks elsewhere. That can decide a block, but did not in these runs.
- An iceberg asks whether a block lies in an ellipse. If that is a circle, some blocks lie exactly on its edge, and the last bit decides. Every such block shifts the random numbers of all that follow, so the rest of the iceberg looks different. That is about one iceberg in fifty.
- So in a frozen ocean one iceberg in fifty has another shape than an unchanged game on this machine gives it. On other processors other icebergs differ. Not tried on x86.
- Logarithm and power are followed in the same way (`curve.blood`), for dripstone columns and for normal numbers.

The proofs replace `Math.sin` and its like by `StrictMath` in the game's world generation (`Watch.java`), and one check of `prove.py full` counts what differs without that.

## The Overworld

53 of 57 biomes are complete. Counted are chunks with that biome which the engine decorated alone and exactly as the game does, in squares around the nearest place of every biome, three seeds, 7,721 chunks, 0 blocks, heights, updates or block entities wrong, 0 chunks given back. Underground biomes count with those above them.

| Biomes | Chunks |
|---|---|
| Forests | birch_forest 343, cherry_grove 138, dappled_forest 261, dark_forest 261, flower_forest 205, forest 1100, grove 297, old_growth_birch_forest 222, old_growth_pine_taiga 111, old_growth_spruce_taiga 135, pale_garden 133, snowy_taiga 326, taiga 245, windswept_forest 88 |
| Jungles and savannas | bamboo_jungle 155, jungle 237, sparse_jungle 315, savanna 353, savanna_plateau 101, windswept_savanna 118 |
| Open land | meadow 174, mushroom_fields 159, plains 880, snowy_plains 419, sunflower_plains 126, ice_spikes 195 |
| Mountains | frozen_peaks 138, jagged_peaks 136, snowy_slopes 200, stony_peaks 117, windswept_gravelly_hills 120, windswept_hills 150 |
| Badlands | badlands 108, eroded_badlands 53, wooded_badlands 70 |
| Water and shores | beach 419, cold_ocean 349, deep_cold_ocean 225, deep_frozen_ocean 123, deep_lukewarm_ocean 177, deep_ocean 184, frozen_ocean 273, frozen_river 243, lukewarm_ocean 364, ocean 373, river 1171, snowy_beach 168, stony_shore 144, warm_ocean 95 |
| Caves | deep_dark 1545, dripstone_caves 1942, ice_caves 639, lush_caves 1415 |
| **Not complete** | desert lacks `fossil` and `template` (the well), mangrove_swamp and swamp lack `fossil`, sulfur_caves lacks `template` (the spring) |

- A chunk is left to the game if one of its 3 x 3 chunks has a biome that is not complete. Both missing types place templates; the structures build them.
- What else grows in those four biomes is proven feature by feature beside a real server (90,042 features placed there and elsewhere, 0 wrong), not in whole regions.
- Three squares with structures in them, 668 chunks by the engine alone and 100 by the game: 0 wrong.
- Not known, and given back when met: walls, crops, redstone and other things that people place, beside a tree.

**Giving a chunk back.** The engine writes while it works, so it notes what was there. If it meets something it does not know, `World.undo` takes all of it back: blocks, heights, lists and the second stream of random numbers. The proofs check that.

## Rules of blocks are asked from the game

Where a block can stay and what it answers to a new neighbour is code of each block. `Asked.java` puts every state of the game into a tiny made-up world, notes which places the game looks at, tries all states there, and keeps the answers as small trees of questions. `src/asked.blood` walks them. So a mod that changes such a rule changes the engine, and nothing of it is written down here.

- **Covered:** where 347 of 352 blocks with a rule can stay, and what all blocks with up to 160 states answer, but doors and chorus plants.
- **Cost:** 495 million questions, 80 s of processor time with a busy machine, 33 s on 20 threads that were half taken. With `-Dvessel.asked=FOLDER` the answers (1.6 MB) are kept, and opening a level takes as long as before. The name of the file depends on the files of the game and its mods, all block states and all tags.
- **How sure:** states that look alike (class, tags, faces, fluid) are asked about together, and every split is checked with about 14,000 states. `PlantProof` and `TreeProof` compare with the game itself: every state on, under and beside every plant, 1.8 billion answers, and 3.2 million changes among random blocks.

## The Nether and the End: no Java for decoration

Every feature of both dimensions is native and exact, so all their biomes are complete. What is left to the game there is structures.

| Biome | Features of its own types | File |
|---|---|---|
| End, highlands, small islands | chorus plants, islands, gateways, platform, spikes with their crystals | `src/end_*.blood` |
| End midlands and barrens | none | |
| Basalt deltas | pools, column clusters, blobs, `count_on_every_layer` | `src/nether_{delta,columns,blob,layers}.blood` |
| Crimson and warped forest | huge fungi, vines, wart | `src/nether_{fungus,spread}.blood`, `plants.blood` |
| Soul sand valley | pillars | `src/nether_pillar.blood` |
| All of the Nether | glowstone, fire, mushrooms, springs, ores | `src/nether_{spread,scatter}.blood`, `plants.blood`, `ore.blood` |

**Proof.** `DimensionProof.java` decorates whole regions twice in the fixed order, once with the game and once with the engine alone on the blocks it left itself, and compares blocks, four height maps, fluids and blocks to update, end crystals and where gateways lead. Chunks in which a piece of a structure stands are done by the game, and the engine goes on from there. `made-up` does the same in ground full of all that the features ask about. `FeatureProof` places each feature alone, without its rarity.

**Facts that are easy to miss**
- `count_on_every_layer` finds the positions on all layers before the first one is used.
- Column clusters never look for ground in the middle of a group: the search there has 0 steps. They also draw a height that can only be one.
- A pool changes a block only between four full ones with air above, and each block it fills can make room for the next, so the order from the middle outwards counts.
- Only 16 bits of a number drawn from the seed decide how high each spike is, so there are 65,536 orders of spikes at most.
- A later block takes a gateway's destination with it.
- Huge fungi compare a height in the world with how much the generator builds (`gen_depth` in the document), whatever its lowest block is.

**For the host:** `vessel_terrain_features_extras` tells what blocks can not say: end crystals and destinations of gateways.

## The proofs

`prove.py short` asks each of them for a little, `prove.py full` for as much as is claimed here, and then runs `breaks.py`.

| Proof | What it compares |
|---|---|
| `DimensionProof` | whole regions in the fixed order, the engine alone on its own blocks |
| `FeatureProof` | each placed feature alone: beside a real server, and in seven kinds of made-up ground; also the order of sets and the last bits of sine, logarithm and power |
| `PlantProof` | on, under and beside which states each plant lives |
| `TreeProof` | every tree on six kinds of land, and what blocks answer to a new neighbour |
| `breaks.py` | that each of these notices a mistake made on purpose, at least one in every file of features |

It can not see how scattered ores round exact halves (one draw in ten million).
