# Performance ledger: material rules and carvers

Every try to make `Worker.surface` faster, also the rejected ones. Machine: NVIDIA GB10, one Cortex-X925 core at 3.9 GHz, pinned, load 60 to 90 from other work. A throwaway C program calls the library on two times two regions of 32 x 32 chunks, seed 120265299357559, and counts the instructions and cycles of `vessel_terrain_surface` alone, median of 3 passes. Cycles of one build differ by up to 5% between runs on a loaded machine. A hash over all blocks and height maps was the same in every kept row, in the Overworld, Nether, End, amplified, `caves` and a patchwork of all biomes.

Numbers are thousands per chunk, with rules, carvers and height maps: Overworld / Nether.

| Try | Cause it rests on | Instructions | Cycles | Verdict |
|---|---|---|---|---|
| Start: each rule answers a stretch of a column, one program per kind of biome, tunnels walked once per 16 x 16 chunks | | 4,704 / 2,961 | 835 / 486 | |
| Make the random draws of a band once per chunk | arithmetic | 4,689 / 2,958 | 831 / 510 | no gain alone; replaced by the next but one |
| Rules that ask only for the height become a list of answers | too much work: the same questions with the same answers in 256 columns | 4,480 / 3,079 | 790 / 510 | kept |
| Sort the layers of biomes once per 16 columns, pick four blocks at once | too much work | 4,190 / 2,914 | 782 / 506 | kept: 15% in the patchwork of biomes |
| Draw bands into bytes and settle 16 blocks at once; ask cheap conditions first | too much work, branches | 4,106 / 2,849 | 746 / 465 | kept |
| Note the rock of a column once; no copy of columns that carvers touch | memory: 384 bytes copied one by one in 80 columns, and read again twice | 2,926 / 2,555 | 569 / 426 | kept |
| Look for tops and ore 64 blocks at a time | arithmetic | 2,779 / 2,570 | 560 / 429 | kept, within the noise in cycles |
| Ask each rule once for all columns instead of all rules for each column | wrong guesses and calls: 2,600 to 3,600 calls per chunk, each to a different rule than the last | 2,273 / 1,978 | 519 / 348 | kept |
| Walk tunnels for 32 x 32 chunks instead of 16 x 16 | too much work: starts up to eight chunks outside count for 2.25 and not 4 chunks each | 2,061 / 1,849 | 440 / 304 | kept; costs 12 MB per thread |
| The same for 8 x 8 | | 4,445 / 3,284 | 1,138 / 674 | rejected; the test order does not suit it either |
| Heights of a ball for eight columns at once in single precision, the exact formula only near a whole number | arithmetic | 2,073 / 1,841 | 426 / 294 | rejected: within the noise, since carving is only 3% after the row above |
| Note ore codes in the same pass as the rock | too much work | 1,948 / 1,870 | 398 / 303 | kept |
| Test whether 64 blocks are all air before asking which | arithmetic | 1,943 / | 376 to 401 against 390 to 422 | rejected, within the noise |
| Draw bands column by column instead of row by row | memory | 2,023 / | 407 to 429 | rejected |
| (Merge of `terrain-limit`, whose aquifers want boxes and not blocks) | | 2,174 / 1,862 | 462 / 294 | |
| Sort dug blocks into boxes of 5 x 12 x 5 and find their aquifers once per box | too much work: 741 dug blocks per chunk | 1,856 / 1,816 | 338 / 289 | kept |
| Take the level of the land from the values that `terrain.land` keeps | too much work: 5.7% of the step computes four columns that three neighbours compute as well | not built | | open; it would tie the rules to the insides of `land.blood` for at most 5% |

The two tries before the merge brought nothing beyond the noise, so the rounds stopped there. What limits the step now, by share of its cycles in the Overworld: aquifers for dug blocks 28%, the level of the land 6%, noise planes for the rules 4%, carvers 4%, and the rest spread over many short loops, none above 5%.
