# Handover

DEMONSTRATION. Puts finished chunks from native memory into a real 26.4.1 server, to find out what that costs. Nothing here ships. What the other parts of Vessel should build towards is the interface below.

**A finished chunk can go live without the game's stages, tasks and neighbours.** It costs about 0.03 ms on a worker and, with everything up to the packet for a player in the same process, about 0.12 ms on the main thread. From disk the game needs about 0.62 ms, 0.3 ms of it on the main thread. A jump to 637 chunks takes 0.1 to 0.15 s instead of 1.1 s on a busy machine, once Java has compiled the way there ("Up to the player"). The engine also saves chunks, for a tenth of what the game needs ("Saving").

## The interface

Native code makes regions, Java takes them. One region is a rectangle of chunks, best 32 x 32.

| Call | Who | Meaning |
|---|---|---|
| `open(level, numbers)` | main thread, once per level | Starts a level. `numbers` maps the engine's block and biome numbers to the game's |
| `ask(level, x, z)` | main thread | This region will be needed soon. Before a player is moved there, because the move itself asks for a chunk |
| `take(level)` | a Java worker, waits | The next finished region, or nothing when the level closes |
| `free(region)` | the same worker | Java has built its objects and the chunks are written to disk, the memory can go |
| `save(level, record)` | a Java worker | The bytes of one chunk for a region file (`src/save_abi.blood`). For a fresh chunk from its record in the region, for a changed one from a record that Java writes |
| `close(level)` | main thread | No worker is inside any more |

A region is read-only from `take` to `free`. Java keeps no pointer into it. All numbers are little endian. Every chunk starts at a multiple of 8 bytes, a zero offset means "not made, ask the game".

```
region   magic, min x, min z, size x, size z                      5 x i64
         offset of each chunk, x fastest                          i64 each

chunk    x, z                                                     2 x i32
         heights: WORLD_SURFACE, OCEAN_FLOOR, MOTION_BLOCKING,
                  MOTION_BLOCKING_NO_LEAVES                       4 x 37 x i64
         lowest sky source of each column                         37 x i64
         for each section, from the bottom:
           blocks that are not air, fluids, blocks and fluids
             with random ticks                                    4 x u16
           bits per block, bits per biome, has points of
             interest, 0                                          4 x u8
           palette lengths of blocks and biomes                   2 x u16
           both palettes, in the game's numbers                   i32 each, then to 8
           packed blocks, packed biomes                           i64 each
         sky light, then block light, each:
           one byte per section, one more below and above:
             0 nothing, 1 to 16 all blocks at that level less 1,
             17 its 2,048 bytes follow                            u8 each, then to 8
           the arrays
         fluid checks: how many per section, then the places      i32 each, i16 each, then to 8
         ticks: how many for blocks, for fluids                   2 x i32
           place, type, delay * 256 + priority                    i64, i32, i32
         structure references: how many, 0                        2 x i32
           structure, how many, chunks                            2 x i32, i64 each
         NBT of structure starts, block entities, animals, each:
           how many, bytes, the tags one after another            2 x i32, bytes, then to 8
```

Facts about 26.4.1 that are easy to miss:
- Biomes are kept for **every block**, 4,096 per section.
- Bits per block: 0 if a section has one value, else at least 4. Above 8 there is no palette, and the game's numbers follow with as many bits as the largest needs. For biomes the limits are 1 and 3. No number crosses two words. `src/pack.blood` does this.
- Light must be final, so a region needs finished blocks one chunk around it.
- The list of fluid checks also has shapes: blocks that may have to fit their neighbours. Only those belong in it that `terrain.settle.needed` keeps. The others would do nothing, and the game would still ask a dozen blocks around each. The marks it needs come from the game (`Settle.marks`), because data packs change them.

## What Java does with it

1. **Worker:** builds the chunk objects of a region, in tiles of 8 x 8 chunks, those nearest to the player first. Nothing in the game knows them yet.
2. **Light thread:** brings the light of a whole tile in with one task.
3. **Main thread:** when the game first asks for a chunk (`GenerationChunkHolder.scheduleChunkGenerationTask`), it gets the finished one, and all its waiting futures are answered on the spot.
4. **Main thread, between ticks** (`Views`): gives a view its tickets and sends what is ready.
5. **Worker:** writes the region to disk (`Saving`).

| Can be left out | Why |
|---|---|
| Reading files for chunk, points of interest and entities | Nothing of a new chunk is on disk |
| `ChunkGenerationTask`, the twelve stages, both dispatchers | They only order work that is already done |
| One light task per section, 75 messages per chunk to the main thread | The packet carries the whole light |
| Counting blocks, sky sources, height maps | They arrive finished |

| Must stay | Else |
|---|---|
| All eight neighbours are there with blocks and light, though not live | Later changes of light stop at the border |
| Going live, points of interest, tickets on the main thread | The game's maps there have no locks |
| The first tick settles fluids and shapes | Water hangs in the air |
| At the rim of a region, light is pushed into chunks the game makes (`Lights.spread`) | A dark seam. Best is a rim the game never touches |
| The game's own last stage makes the chunk live (`ChunkStatusTasks.full`), so others see it through `ImposterProtoChunk` | Trees of a chunk the game makes beside it grow into it. Its ores do anyway, the game writes them past this guard |
| A chunk that never went live stays a `ProtoChunk` | It would be saved without its animals and with open borders |
| What is on disk wins over a region (`Saving.onDisk`) | Builds of players vanish |
| Who asks for a chunk of a region that is still coming waits for it | The game makes it a second time and the light engine dies |
| A chunk gets its ticket only when everything three chunks around it is here | The same |
| A region arrives only after older chunks there are gone, light included, and leaves the light engine when nobody took it | The light engine counts neighbours twice and dies |

## Up to the player

Where the time of a jump goes that needs no work at all:

- **Tickets.** The game lets four chunks of all views load at a time, and each ticket goes to another thread and back. That makes sense for a disk.
- **Sending.** Once per tick. More than 64 chunks in one batch block the next ones for some ticks.

`Views` gives finished chunks their tickets at once, nearest first, 64 in one go, and works each group off before the next. It sends between ticks, in batches of 64, only to a player in the same process. For others the game's limits stay: they protect a line and a client that the server cannot see. Nothing starts after the next tick is due, so ticks stay regular.

`perf-ledger-arrive.md` has the numbers. What is left is work of the main thread, half of it the game's own bookkeeping of ticket levels and futures.

## Saving

`Saving` replaces the game's way from a chunk to the bytes in its region file. The files are the game's own format, with the compression the player has set. The plain game reads them without the mod.

- **A chunk that has changed:** the main thread copies it into a record, a worker makes the bytes, the game's one thread for the file writes them. The task takes its place in that thread's queue at once, so whoever loads the chunk again gets the new one.
- **A fresh region:** the record is there already. A chunk without animals begins as saved. The first change marks it, and so does its first tick if it had anything planned: ticks and looks leave no other trace, but a copy from before would do them again.
- **What is newer wins.** A fresh chunk is never written over one that is in the file or waits to be.
- **A crash** can lose what was not written yet, never damage a chunk: first all chunks go into free sectors, then the table that points to them. The game does the same.
- **Stopping:** the game waits for all of it before it saves everything and before it closes the files.

The game keeps to its own way for sections with more than 256 kinds of blocks and for chunks whose record is larger than half a megabyte. Entities and points of interest are always saved by the game. A record must come from the engine or from `Capture`: a damaged one is refused if that shows, but this is no defence against bad data.

Leaving fresh chunks out of the save would now spare 0.1 ms and about 10 KB each. It would need a stamp of game, engine, seed and data packs in the save, and the world would have holes without the mod. Not worth it.

## What Marrow has to offer

- Calls into the mod before `ChunkMap.scheduleChunkLoad` (any thread) and `GenerationChunkHolder.scheduleChunkGenerationTask` (main thread), both able to answer instead of the game. `ClassFileHooker` has `HEAD_VETO`, which can only stop a method; these two must return an object.
- Java of the mod in the game's class loader, with access to private members of the classes in `Agent.OPENED`, and one more constructor (`Agent.countedSection`).
- Native memory that Java can read until the mod frees it, and one waiting call on a Java worker.
- Hooks for level start (registries, seed, numbers), chunk unload, and level close before the native library goes.
- For the way to the player: a veto for `DistanceManager.PlayerTicketTracker.onLevelChange(long, boolean, boolean)`, a call when the game's queue has removed a ticket, one before `ServerChunkCache.pollTask` that can answer "I did something", and one before `ServerChunkCache.tick`. And a word before a player is moved far, so that the region can be asked for first.
- For saving: a call before `ChunkMap.save` that can answer in its place, and one before `ChunkMap.saveAllChunks` and `close` that may wait. Private members of `RegionFile`, `IOWorker` and `LevelChunkTicks`.

## Try it

`compare.py` runs four real servers and compares blocks, biomes, heights, light, block entities, ticks, structures, points of interest and entities, fresh, after 200 ticks, and after saving and loading. Two plain servers show how much the game differs from itself. `Driver.java` lists the commands for own experiments. `Packing.java` checks and times `src/pack.blood`.

```sh
JAVA_HOME=<JDK 25> python3 terrain/handover/compare.py <Prism Launcher folder> <new folder> direct [--engine <libterrain.so>]
```

With `--engine` the engine also shortens the lists for the first tick and saves. Then the script lets the game look at every place that was left out, compares each saved chunk with the tags the game would have written, and loads the engine's files with the plain game's code. Three of four worlds held. The fourth missed the limit in the order of ticks that were planned at the same moment (17 chunks, 11 allowed); seven plain servers differed there from each other by 5 to 17.

Two things the game does itself, so nobody looks for them here: it spoils sky light when it loads a chunk from disk (thousands of blocks in 1,296 chunks, always too bright), and it writes every chunk it has loaded back to disk, changed or not. The `disk` way goes through the same loading code and gets the same wrong light.

To compare another engine: `... <new folder> plain -- -javaagent:engine.jar`. Decoration depends on the order of chunks in the plain game, so two plain servers never agree on trees and ores.
