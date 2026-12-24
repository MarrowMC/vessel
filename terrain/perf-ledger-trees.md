# Speed ledger: trees

One call places all trees of a biome's tree feature for one chunk, selectors and refused positions included. Real terrain of seed 11, six chunks per biome, blocks copied in fresh before every call, so the caches are as cold as after another feature. Cycles and instructions are counted by the processor around the call, median of 60 to 300 calls, on a Cortex-X925 with about 100 other busy threads. 3,900 cycles are 1 microsecond when the core is free. Rounds were measured by turns with the version before.

| Round | Change | Forest | Jungle | Mangroves | Verdict |
|---|---|---|---|---|---|
| 0 | First exact version. The tree's own blocks are bits, the ground is read and written block by block | 262,000 cycles, 1,248,000 instructions | 386,000 / 2,315,000 | 1,457,000 / 6,152,000 | base |
| 1 | Edges: bits say which faces can matter, distances of leaves spread a step at a time | 235,000 / 1,071,000 | 425,000 / 2,080,000 | 1,155,000 / 5,380,000 | kept |
| 2 | Plants and vines that will stay are found once instead of being asked at every face. Litter finds the open ground of its box first, as bits | 222,000 / 950,000 | 288,000 / 1,391,000 | 1,087,000 / 4,339,000 | kept |
| 3 | Litter divides by multiplying | 198,000 / 945,000 | noise | noise | kept |
| 4 | A leaf that is there already is not placed again; scattered leaves divide by multiplying | noise / 955,000 | noise / 1,406,000 | 800,000 / 3,756,000 | kept: 1% more instructions where crowns do not overlap, 14% fewer where they do |
| 5 | Open ground read as a slice, empty columns skipped | 195,000 / 903,000 | 276,000 / 1,381,000 | 794,000 / 3,723,000 | kept, at the edge of the noise |

Rejected:
- Eager bits for litter with a division per draw (part of round 2 alone): 11% fewer instructions, no fewer cycles. Three divisions per try were the limit, which round 3 removed.
- A mask for each of the six sides of every block that can answer: cost more to fill than it saved. One mask is enough.
- Copying the ground into a box of bits before the tree grows: not built. Of 90 instructions per leaf about 25 are the reading, and a copy reads more blocks than most trees ask for.

Now, against the game in the same chunks (best of 40 rounds, each a sum over six chunks; ours are medians on the busy machine):

| Tree feature of | Ours, microseconds per chunk | Game | Factor |
|---|---|---|---|
| Forest | 52 to 60 | 2,770 | about 50 |
| Birch forest | 24 to 33 | 718 | about 25 |
| Taiga | 26 to 34 | 709 | about 24 |
| Dark forest | 66 to 82 | 1,951 | about 26 |
| Jungle | 69 to 87 | 2,436 | about 31 |
| Cherry grove | 57 to 65 | 2,045 | about 33 |
| Swamp | 28 to 41 | 577 | about 17 |
| Old spruce taiga | 39 to 47 | 1,019 | about 24 |
| Savanna | 14 to 17 | 146 | about 9 |
| Dappled forest | 38 to 46 | 1,049 | about 25 |
| Pale garden | 91 to 93 | 1,899 | about 20 |
| Mangrove swamp | 204 to 216 | 6,145 | about 29 |

- The target of 50 microseconds holds in six of twelve. A forest needs 195,000 to 215,000 cycles, 50 to 55 microseconds on a free core (computed, not measured).
- What limits it now, forest: litter 35% of the instructions (2,600 tries per chunk with three random numbers each, and the numbers are the game's), edges 28%, leaves 15%.
- Next, if it matters: leaves written column by column with one look at the height maps; mangroves, where 70 tries per crown hit 75 blocks.
- Reading a data pack takes 0.6 to 2 seconds per dimension for all features. Not looked at.

## Answers of blocks from the game instead of tables

The rules of blocks beside a tree are now small trees of questions, found by asking the game (`src/asked.blood`). Same harness, 101 calls per chunk, pinned to one core, old and new by turns, twice. Thousands of cycles:

| Round | Change | Birch and oak | Jungle | Mangroves | Dappled forest | Verdict |
|---|---|---|---|---|---|---|
| 0 | Tables by class name | 159 to 171 | 234 to 254 | 675 to 694 | 109 to 121 | before |
| 1 | Questions, a node of 52 bytes, every leaf goes through one | 193 to 200 | 307 to 315 | 804 to 857 | 129 to 135 | too slow |
| 2 | Nodes of 16 bytes, what leaves do beside air is kept, states whose changes nobody can tell apart are marked | 175 to 176 | 284 to 285 | 784 to 791 | 114 to 116 | kept |
| 3 | Sides that ask the same in another order share one tree | 168 to 170 | 257 to 258 | 752 to 755 | 111 to 114 | kept |

What is left: jungle 8% and mangroves 11% slower, birch and oak 4%, the other nine within the noise. That is 5 to 19 microseconds for a chunk of these biomes. Vines cost it: they ask the block beside them before the one above, and that one lies in another column.
