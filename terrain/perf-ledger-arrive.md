# Performance ledger: arrival

Every try to bring finished chunks to a player sooner and to disk cheaper, also the rejected ones. Machine: NVIDIA GB10, cores 17 to 19 (Cortex-X925), shared with other work, load 34 to 100. So times are **not confirmed** on a quiet machine. "Busy" is CPU time of the main thread, which other work cannot add to. Region: Overworld, seed 120265299357559, 38 x 38 chunks around (1020, -680).

## From a jump to 637 chunks (view distance 12)

Same process as the player. Medians, first two jumps of a process left out.

| Try | Cause it rests on | Result | Verdict |
|---|---|---|---|
| Start: finished chunks, the game's tickets and sending | | 1.00 to 1.10 s at load 90, busy 175 to 205 ms | |
| Tickets of finished chunks at once, sending between ticks | waiting: the game lets four chunks of all views load at a time, each takes two trips to another thread and back, and a batch of more than 64 chunks blocks the next for ticks | 0.34 to 0.45 s at load 90, busy 130 ms | kept |
| Ask whether the queue is empty, not for its length | too much work: `ConcurrentLinkedQueue.size` walks the queue, 14% of the main thread | with the next row busy 86 ms | kept |
| The engine leaves blocks with nothing to do off the list for the first tick | too much work: 107 blocks per chunk are looked at, 4 change anything | list 107 to 45, with the same region busy 115 to 86 ms | kept |
| The same for walls that never answer, and with sand as a wall | the same | list 45 to 16, busy 69 to 79 ms | kept |
| Region in tiles of 8 x 8, nearest first, each with its own light task | waiting: nobody could go live before the last chunk was built | region after the jump: 213 to 149 ms, in place after 54 instead of 117 ms | kept; needs two repairs, see below |
| 16, 64, 256 tickets in one go | | no difference | the test was blind: a mistake let all tickets in before the first was worked off |
| The same after the repair: 16, 32, 64, 128 | graph of ticket levels walked once per batch | 117 to 128, 112 to 129, 94 to 95, 92 ms | 64: 128 makes ticks longer when the region is still coming |
| Nothing of ours after a tick is due | waiting: the game goes on with chunks for 50 ms more | longest time from tick to tick 91 to 50 ms | kept |

Everything together, servers taking turns, load 59. In brackets smallest and largest. "Before" is the first row with today's agent: its tiles and its shorter path for light are in it, the tickets, the sending and the short lists are not.

| Way | Jumps | Up to the last chunk, ms | Longest tick, ms | From tick to tick, ms | Busy, ms | First jump of a process, ms |
|---|---|---|---|---|---|---|
| The game, from disk | 12 | 1,106 (782 to 1,598) | 10 | 52 | 196 | 2,366 |
| Before | 16 | 302 (244 to 547) | 15 | 53 | 150 | 849 |
| Now, region is here | 16 | 146 (93 to 305) | 14, at most 33 | 56 | 93 | 468 |
| Now, region comes after the jump | 16 | 176 (134 to 343) | 14, at most 37 | 57 | 99 | 696 |
| Now, player joins, region is here | 16 | 144 (104 to 275) | 16, at most 74 | 49 | 94 | 942 |
| Now, player joins, region comes after | 16 | 178 (109 to 295) | 18, at most 48 | 57 | 100 | 1,562 |

At load 34 a jump into a region that is here took 94 and 95 ms (6 jumps), the main thread was busy for 78 to 79 of them. So 0.1 s is met only when the main thread gets its core, and not in the first jump of a process, where most of the time goes to Java code that is not compiled yet.

When half and all of the chunks reach each step, ms after the jump:

| Step | The game | Now, region is here | Now, region comes after |
|---|---|---|---|
| Region is in place | | before | 69 |
| Live | 569, 1,161 | 55, 140 | 86, 148 |
| Ticking | 624, 1,161 | 87, 142 | 99, 158 |
| Sent | 550, 1,195 (first 94) | 79, 143 (first 34) | 93, 163 (first 48) |

Repairs that the comparison forced, all by a wrong result:
- A chunk whose tile was still coming was asked for by the teleport itself, so the game made it a second time and the light engine died. Now such a request waits for the tile.
- A section without blocks around it in its own tile lost its light, although the next tile has blocks beside it (65,536 blocks of sky in 17 chunks).

## First tick

| Try | Result | Verdict |
|---|---|---|
| Leave out what is certain to do nothing (`src/settle.blood`) | 5 to 13 us per chunk in the engine. Overworld 115,000 of 149,000 places left out, 0 wrong; Nether 94 of 1,170 | kept |
| Deliver the settled blocks themselves | not built. 4 places per chunk do something, and what they do reaches into chunks beside them and depends on which chunk ticks first. Two plain servers differ here. | refused: there is no single right answer to be equal to |

## Packing palettes

1,444 chunks, 24 sections, warm. Cycles are samples inside the library, blocks and biomes of one chunk together.

| Try | Cause it rests on | Cycles per chunk | Verdict |
|---|---|---|---|
| Start | | 483 k | |
| One pass over columns, codes in bytes, words turned 8 x 8 bytes at a time | arithmetic: every block was shifted into its word alone | 258 k | kept in part |
| Value by value, a pass over all columns for each | wrong guesses: values per column cannot be foretold | 271 k; 1 pass 414 k, 3 passes 276 k, 5 passes 265 k | kept in part |
| Look every block up in a table of 65,536 codes | the same | 1,012 k: the way that adds a new value breaks up the loop | rejected; retry if Blood keeps cold calls out of loops |
| Copy the section into an array of fixed size first | arithmetic: 12 of 20 instructions checked bounds | 197 k | kept |
| 1, 2, 4 and 8 bits with one routine | arithmetic: biomes went through 4,096 bytes in between | 188 k | kept |
| Keep a list of the columns that still have unknown blocks | too much work: 12 values per section, the last ten are in few columns | 175 k | kept, and shorter |

175 k cycles are 0.045 ms at 3.9 GHz; measured 0.047 to 0.055 ms against 0.12 to 0.19 ms before. The goal of 0.03 ms is **not met**. What is left: 43% marking values, 21% copying the section, 12% finding out that a section holds one value, 18% turning.

## Saving

One thread, 1,024 chunks, without the write itself.

| Step | The game | Engine |
|---|---|---|
| Copy, main thread | 0.020 ms | 0.029 ms |
| Tags | 0.315 ms | |
| Bytes and deflate | 1.168 ms, 9.0 KB | 0.097 ms, 10.4 KB, all steps |
| Bytes and lz4 | 0.255 ms | 0.082 ms, 14.7 KB, all steps |

In a real server, 1,297 changed chunks up to the last write, two servers each: all Java threads 1.33 to 1.36 ms per chunk before, 0.15 to 0.17 ms now, 1.84 to 1.97 s before, 0.14 to 0.42 s now. The main thread's part grew from 0.028 to 0.036 ms to 0.047 to 0.060 ms per chunk.

| Try | Result | Verdict |
|---|---|---|
| Deflate at level 1, 4, 6 | 0.097 ms and 10.4 KB, 0.227 ms and 9.1 KB, 0.272 ms and 8.8 KB | 1; 4 if files must not grow |
| lz4 | 0.082 ms, 14.7 KB | the player's setting decides, as before |
| One write for all chunks of a row and one for the table | 1,297 fresh chunks to disk: 3.55 s to 0.045 s until the game says saved | kept |
