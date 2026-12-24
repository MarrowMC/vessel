# Speed ledger: features of the Nether and the End

All features of a chunk together, decorated in the fixed order of turns, 18 x 18 chunks per area, one Cortex-X925 core on a machine with about 75 other busy threads. Cycles and instructions are counted for the thread alone, so other work adds little to them; 3,900 cycles are 1 microsecond when the core is free. After every round the blocks and height maps of all areas were the same as before.

Areas: A (seed 7, from chunk 20 20) has many basalt deltas, B (seed 90210, from -40 10) has none. End: seed 7, from chunk 95 45.

| Round | Change | A, cycles / instructions | B | Verdict |
|---|---|---|---|---|
| 0 | First exact version | 819,000 / 3,175,000 | 370,000 / 1,025,000 | base. End 12,800 / 55,700 |
| 1 | Floors of a column found once, 16 blocks at a time; pools as rows of bits; columns walk along memory and ask sets instead of a tree of tests; blobs write blocks only | 593,000 / 1,833,000 | 366,000 / 1,036,000 | kept |
| 2 | A feature that asks for the biome before it can leave the chunk is tried only if the chunk itself has the biome, not one of its neighbours | 554,000 / 1,572,000 | 321,000 / 781,000 | kept. End 4,800 / 14,700 |
| 3a | Fire, mushrooms: draw a try, look at both blocks, ask the full test only for the few that pass | 602,000 to 617,000 before | 323,000 to 375,000 before | fewer instructions (B 650,000), time within the noise: the processor waits for blocks |
| 3b | The same with one branch for both blocks | 560,000 | 299,000 | step to 3c |
| 3c | Draw all tries first, then look at all of them, so that many blocks are waited for at once | 552,000 / 1,487,000 | 292,000 / 669,000 | kept. Fire in B 46,000 to 31,000 cycles |
| 4a | Pools read only the layer itself first, what is above and below only where all four sides are full | deltas 80,000 to 89,000 | | rejected: inside rock all sides are full, so nearly nothing is refused early |
| 4b | Pools read the layer and the one above; blobs replace without a branch | 478,000 / 1,471,000 | 265,000 / 670,000 | kept. Blobs 58,000 to 33,000 |
| 5 | Floors: distances from runs of states instead of pairs of comparisons | 476,000 / 1,454,000 | no change | kept, 1% of the instructions, 3% of the cycles at most |

## Where it stands

| Area | Before, best of 3 | Now |
|---|---|---|
| A | 212 us | 122 us |
| B | 94 us | 65 us |
| Seed 90210, from 300 -300 | 112 us | 84 us |
| Seed 7, from -500 200 | 96 us | 69 us |
| Seed 11, from 60 700, nearly all deltas | 299 us | 146 us |
| Mean of the five, 1,620 chunks | 163 us | **97 us**, target 150 |
| End, islands far out | 3.3 us | **1.2 us**, target 50 |
| End, the middle with its spikes | 3.3 us | 1.3 us |

With the features of the Overworld and trees merged in, the mean is 94 us and the blocks are the same.

Inside the proof, where the game and its compiler share the core, the clock shows 600 to 900 us per Nether chunk for the engine and 6,000 to 9,000 for the game. How much of that a finished host will see is not known.

The game needs 2,800 us per Nether chunk and 120 us per End chunk (`life/README.md`, another set of chunks, all threads of the server at work). So take 29 and 100 times as rough.

**Stopped here.** The last round found 1 to 3%. What limits it now:
- Ores are 60% of B (150,000 of 257,000 cycles): `ore.blood`, not touched here. A fifth of that waits for blocks, a seventh for square roots.
- Everything else mostly waits for blocks. Copying the 3 x 3 chunks into the cache just before changes nothing (517,000 against 529,000 cycles in A), so it is the second level cache that is waited for, not the memory: only a smaller world would help, such as leaving out the empty upper half of the Nether.

Not tried: joining the tries of the plants of the two forests, whose block is drawn only after the place has passed; one pass over all columns for deltas and both kinds of basalt columns.
