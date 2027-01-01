# Performance ledger: whole regions

Machine: NVIDIA GB10, pinned to three cores that others use as well, load 60 to 120. CPU time of the whole process, so only differences above about a tenth mean anything. Overworld, seed 120265299357559.

## The layout, thought through twice

| | A chunk spread out | What it asks of the other steps |
|---|---|---|
| **Chosen: 16 bit numbers in light's order, columns of the whole height** | 196 KB | nothing: light, ores and geodes read it already. The terrain bytes are widened once |
| Bytes with a list of states per chunk | 98 KB | decorated chunks have more than 256 states; light needs a table for each block instead of four comparisons; every feature must look numbers up both ways. Saves about 0.01 ms in light |
| Cubes of 16 x 16 x 16 with a list of cubes | about 90 KB | terrain, carvers and most features go up and down columns and would cross cubes. Packing would be simpler |

Widening costs 0.02 ms a chunk. Chunks that wait are kept packed, 35 to 50 KB a record with biomes and light, so the size of a spread out chunk only counts for the chunks at work.

## Tries

| Try | Cause it rests on | Before | After | Verdict |
|---|---|---|---|---|
| In the server: one square of carver marks per level and not per thread | too much work: the game's threads take chunks in no order, and each walked 32 x 32 chunks of tunnels again and again | engine 27% of the server's CPU time, the most of it carvers | 9% | kept; without it the material rules in Blood gained nothing in a real server |
| Biome of a block from whole numbers, four blocks at once | arithmetic: 64 distances in doubles for each four blocks | terrain call 0.77 ms a bare chunk | 0.74 | kept |
| Pack biomes as rows of sixteen, without spreading 4,096 numbers out | too much work, memory | terrain 0.735, finish 0.313 | 0.709, 0.293 | kept |
| Carvers by squares of 16 on demand, and not the whole frame first | waiting: one thread walked while the others stood | first chunk waits for the whole frame | for one square | kept for the player who waits; costs a sixth more in this small part |
| Another repeating order of 3 x 3 turns | too much work: 25 x 25 finished chunks need 1,680 bare ones | all 40,320 orders tried | the best needs 1,644 | rejected: 2% |

## Inside the game's own pipeline

`demo/servers.py speed`, 14 rounds by turns, squares of 32 x 32 chunks, the last seven counted, load 46 to 57, others used about two of the three cores:

| | ms CPU per finished chunk | chunks/s |
|---|---|---|
| The game | 22.4 (18.5 to 25.7) | 26 |
| Noise stage only | 15.8 (13.3 to 23.0) | 31 |
| The whole terrain step | 10.6 (7.2 to 18.1) | 49 |

## Memory

Three threads, the 637 chunks of a jump of view 12 with their rim, Overworld. In use at the end, by who asked for it, with a preloaded library that notes the caller of every piece of 4 KB and more:

| | Before | Now | What changed |
|---|---|---|---|
| Chunks that wait for the next plan, and spare ones | 217 MB | 116 | a chunk that waits is folded: only sections up to the highest one with a block, 64 KB instead of 200. 50 MB are spare: with 64 spread out chunks instead of 256 one costs 5% more, for new memory comes page by page |
| Rules of blocks | 87 | 16 | they come from the game now, in small trees (`src/asked.blood`), and no second copy of the features stays open |
| Memory for noise | 60 | 30 | starts and land share one worker in each thread |
| Templates of structures | 54 | 29 | in a shelf with the numbers of this host (`handover/Shelf.java`); packed with LZ4 they were 9, but a thread had to read them as the game saves them |
| Marks of carvers | 44 | 44 | |
| All else | 105 | 75 | |
| Sum | 567 | 311 | |

The process holds more than is in use: 200 MB from reading the documents of a level and holes between spread out chunks. With `mallopt(M_MMAP_THRESHOLD)` at 128 KB and one `malloc_trim`, both said by the host (`demo/region/Crew.java`), it holds 320 to 390 MB during six jumps, where it held 570 to 710. An earlier figure of 2,129 MB counted Java's heap.

## Where it stands

By turns, three shared cores, load 39 to 57, three rounds each. "Before" made the same mistakes as the ledger's older numbers: a race, and other chunks after some were forgotten. CPU time is that of the whole process.

| | Before | Now | The game |
|---|---|---|---|
| A finished chunk, squares of 32 x 32 | 2.01 ms (2.00 to 2.01) | 2.02 ms (2.01 to 2.18) | |
| Jump of view 12, 637 chunks, fifth one | 2.1, 4.2, 4.5 s; 6.7 to 9.5 ms each | 2.6, 2.2, 2.8 s; 6.9 to 7.5 ms each | 8.0 s; 23 ms |
| Jump, cold | 5.7, 4.4, 7.6 s | 4.9, 3.6, 6.2 s | 13.5 s; 40 ms |
| Join, fifth one | not measured | 2.8, 2.6, 3.3 s; 9 to 11 ms each | 7.5 s; 25 ms |
| Join, cold | not measured | 4.5, 3.5, 5.2 s | 7.5 s |
| Flight, view 12 | 3.32 ms (2.73 to 3.54), 438 to 943 chunks/s | 3.15 ms (3.09 to 3.82), 700 to 798 chunks/s | |

So correctness costs nothing that this machine can show. What the game says about its blocks costs 71 s of processor time, 33 s on six cores, when the first level opens and no answers are kept; afterwards a level opens in 3 to 6 s.
