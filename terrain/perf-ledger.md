# Performance ledger

Every try to make the engine faster, also the rejected ones. Machine: NVIDIA GB10, one Cortex-X925 core, 128 bit vectors, load 60 to 80 from other work. Instructions and cycles are counted for the engine's own thread, so other work does not add to them. Per chunk, seed 120265299357559, 1,000 chunks in squares of 10 x 10 neighbours. Cycles of one build differ by up to 5% between runs, so only instructions can show small gains.

Every kept row passed the three checks of `prove.py`: 1,400 chunks, 800,210 function values, 8 threads.

| Try | Cause it rests on | Overworld, instructions | Verdict |
|---|---|---|---|
| Start | | blocks 18.31 M, biomes 3.31 M | |
| Bound all steps for the chunk, its quarters and single cells, and compute only corners that can matter | too much work: 51 of 768 cells have a surface in them, but all corners were computed with all noises | blocks 10.39 M | kept |
| One biome search per climate column and layer of depth, from a table of the cells between biome borders | too much work: 96 searches per column that differ in depth only, 7,595 biomes want 4 depths | biomes 0.55 M | kept |
| Compute functions that ignore the height once per chunk and keep them for neighbours, biomes, density and aquifers | too much work: each chunk computed 25 + 121 + 16 columns of the same functions, 16 of them are new | blocks 8.56 M, biomes 0.64 M | kept |
| Find the aquifers that can matter to a cell once, then compare only those; ask the barrier noise only if it can decide | too much work: 5,440 blocks per chunk compared 12 aquifers each, in most cells all that matter hold the same fluid | blocks 7.53 M | kept |
| Take gradients from a 16 entry byte table instead of loading and transposing them; half coordinates keep the bits | arithmetic: 240 instructions per layer and four rows, most of them moving gradients | blocks 7.01 M, cycles 1.30 M to 1.25 M | kept |
| Collect 16 lattice hashes in one register before the table | the same | 7.04 M, but cycles up to 1.45 M: one long chain of inserts | rejected; retry if Blood gets a table look-up over 64 or 256 bytes |
| Keep noise samples and corners on the border between chunks for the neighbour | too much work: a chunk owns 16 of its 25 corner columns, 1 of 4 and 4 of 9 sample columns | blocks 6.09 M | kept |
| One loop per operation for bounds, finite bounds without checks for lost numbers; steps that only pass a value on have no values of their own | too much work: about 160 instructions per operation and eight rows, and values filled for steps nobody reads | blocks 5.45 M | kept |
| Gather the twelve aquifers of a group once, compare them four at a time, write eight blocks at once, ask for the exclusion last | too much work: the dearest question (up to 58 noise layers) was asked first, and its answer matters only where the flood noise allows a fluid. How often that is was not counted | blocks 4.92 M | kept |
| Bound steps that depend on the height once per world; let values that nobody reads any more give up their place | memory: 23,000 first level misses per chunk | blocks 4.81 M, cycles 1% down, within the noise | kept for the smaller memory |
| Bound for the parts of a chunk only what mattered in the whole chunk | too much work | 4.80 M, no change: nearly every step matters somewhere in a chunk | rejected; retry if chunks are cut by height first |
| Take the ground far from a chunk from the kept land if it is certain that both formulas agree | too much work: 17.5 single points per chunk at 60 noise layers each; a drift bound shows that 99.8% are the same | blocks 4.73 M, more in regions larger than the 10 x 10 of this test | kept |
| (Test changed: two regions of 32 x 32 chunks, biomes and blocks of a chunk after each other. Before: base 23.60 M, engine 6.93 M for both together) | | | |
| Biomes: a climate beyond the last border has the same nearest biomes as the border | too much work: such columns searched the tree 96 times | both 5.43 M | kept |
| Cut dimensions with more than 56 cells of height into several tapes | they fell back to the old way, and `floating_islands` had become 1.7 times slower than at the start | `floating_islands` 7.20 M to 1.70 M | kept |
| Write fluid blocks one by one after the solid ones, instead of collecting eight and loading them back | memory: a wide load behind narrow stores waits | 5.38 M, cycles 1.00 of before | no gain in time; kept because it is shorter |
| Tell the compiler the processor (`BLOOD_CPU=native`) | arithmetic | cycles 0.96 of before | not used: a released library must run on every processor |
| Build with a profile (`--pgo generate`, then `use`) | wrong guesses and calls | cycles 0.91 of before in the Overworld, 0.95 amplified, 0.97 Nether, 0.99 End | works, but the profile must be made again after every change: for the release build, not in the repository |
| Whole program optimization (`--lto thin`) | | cycles 0.99 of before | rejected, within the noise |
| Bound all quarters, and all 16 columns of cells, with one call per step | too much work: about 610 k instructions, by estimate 80 k of them arithmetic, the rest finds out what to do | not built | open; the largest known waste outside of noise |

## The graphics card

A throwaway C program (OpenGL 4.6 compute shader, NVIDIA GB10, driver 580.159.03) computed the Overworld's `base_3d_noise`, up to 40 layers, on 320 x 49 x 320 corners. Coordinates were prepared on the processor in doubles, the shader works in 32 bit floats with `precise` on every step.

- **Exact:** 0 of 5,017,600 values differ from the game's own class. Without `precise`, 3,289,335 differ, so the check sees a wrong bit.
- **Speed:** 230 to 290 million points per second, warm. The corners of 32 x 32 chunks take 2.8 ms on the card.
- **Round trip, warm:** 0.09 ms for one chunk's corners, 0.21 ms for 64 chunks' worth, 2.8 to 3.3 ms for 1,024. The first call on a sleeping card took 4 ms.
- **One card and one driver only.** Others may treat `precise` or very small numbers differently, so a shipped version must compare a sample on the user's card before it is trusted.
- **What it can give:** corners are only part of the time here. The next factor needs blocks and aquifers on the card as well.
