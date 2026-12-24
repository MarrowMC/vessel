# Speed ledger: light and features

Cycles and instructions are counted inside the library with `perf record`, per finished chunk, on a Cortex-X925 with about 70 other busy threads on the machine. 3,900 cycles are 1 microsecond when the core is free. Regions of 16 x 16 finished chunks with a rim of one chunk, which costs 27% more reading.

## Light

| Round | Change | Overworld | Nether | End | Verdict |
|---|---|---|---|---|---|
| 0 | First version: levels as sets of bits, blocks read as runs | 146,000 cycles, 160,300 instructions | 175,800 / 194,500 | 39,800 / 45,700 | base |
| 1 | States numbered by what they mean for light, so sixteen blocks are sorted by comparisons; sections of only air above a chunk are not read | 74,600 / 90,700 | 120,500 / 163,100 | 29,600 / 35,800 | kept |

- That is 19, 31 and 8 microseconds on a free core, budget 50. Measured on the busy machine, best of 15: 30 to 67, 45 to 218, 11 to 35.
- The game's own engine on the same blocks, all chunks in one go, best of 8: 990 to 1,440, 2,700 to 2,980 and 670 to 720 microseconds per chunk.
- Where the cycles go now, Overworld: reading blocks 47%, spreading 24%, writing half bytes 22%.
- **Stopped here.** Another factor of two would give 10 microseconds, 1% of the budget of a finished chunk. What limits it: reading 2 bytes per block from memory. One byte per block would help most.

Not tried: larger regions to shrink the rim (13% at 32 x 32 instead of 27%, seen in the times only as noise); writing sixteen half bytes with vector code.

## Features

| Round | Change | Overworld, per chunk |
|---|---|---|
| 0 | Ores and geodes, plain | about 220,000 cycles, 56 microseconds on a free core. In the proof on the busy machine 124 microseconds against 428 of the game for the same features |

- About half of the samples sit on loads that miss the cache: positions are random in 1.7 MB of blocks and 98 KB of biomes.
- Geodes: roughly 700,000 cycles each for noise alone (from about 33 geodes), but only one in 24 chunks tries one.

**All features of the Overworld**, 193 of 197. Four squares of 16 x 16 chunks of real ground without decoration: o0 (jungle edge, few caves), o1 (jungle over lush caves), o2 (dark forest over lush caves), o3 (dark forest over dripstone and deep dark). Blocks are loaded before the clock starts. Thousands of cycles per chunk; each round ran by turns with the version before, and the result was the same hash unless the row says otherwise.

| Round | Change | o0 | o1 | o2 | o3 | Verdict |
|---|---|---|---|---|---|---|
| 1 | One biome per section where there is only one, one peak per chunk, balls of an ore four columns at once, sixteen blocks replaced at once, noise of geodes only where it decides | 624 | 1,290 | 1,228 | 2,086 | kept. It had one mistake: the largest blob spans three chunks, and the middle one was not asked for its peak |
| 2 | Every write is noted, so that a chunk can be given back | 666 | 1,364 | 1,294 | 2,155 | kept, costs 5% |
| 3 | Sculk: the 19 blocks around a charge are looked at once, before 72 tries to put a vein there | | | | 1,909 | kept, sculk 843 to 609 |
| 4 | Ores: balls inside others found in two sweeps instead of pairs, heights rounded once per column, all columns asked for together, notes sixteen blocks at once | 583 | 1,267 | 1,183 | 1,852 | kept, one kind of stone blob 50 to 37. Blobs with a gap in a column are exact now |

Rejected:
- Tries that end at the first block they look at drawn sixteen ahead, so that their blocks come together: cave vines 70 to 59, everything else the same or slower, in all nothing. Used for ores, too, it cost 7%, because those draw more and the tries ahead are thrown away.
- Sculk remembers where no vein could be put and what was written since: no gain, the charges seldom come back to a place before something near it has changed.
- Shuffling the steps of a charge by number and multiplying instead of dividing: 1% fewer instructions, cycles within the noise. Kept because it is not longer.

The rejected tries of the lane that built the features were not written down, and I found none in its files. One byte per block was planned there and not tried.

| Best of 7, microseconds per chunk, busy machine | o0 | o1 | o2 | o3 |
|---|---|---|---|---|
| Before round 1, as the lane before measured it | 207 | 447 | 405 | 658 |
| Now | 149 | 323 | 302 | 470 |

- **The target is missed:** 0.2 ms on average, no biome above 0.4 ms. The mean of the four is 0.31 ms, and dripstone with deep dark is at 0.47.
- What is left, o1: ores a third, trees and grass a quarter, lush caves a quarter, geodes 5%. o3: sculk a third, ores a quarter, single dripstones a tenth, where three normal numbers for each of about 700 tries are the game's own.
- **One byte per block is not worth it alone.** 17% of an ore's time is still the wait for its columns, and other features wait less than they compute (3.5 instructions per cycle in all). The region engine holds two bytes per block in the same order, y first, so the world can take its blocks without a change; one byte would need a second numbering and a copy.
- Stopped here after two rounds without a gain. What limits it now is the arithmetic of the game's own random numbers and shapes, not memory.
