# Speed of structures: every try

Microseconds per chunk on one pinned core (NVIDIA GB10, 20 cores, load 70 to 105 from other work, so all times are upper bounds and small differences are not confirmed). Overworld, one seed, squares of 32 x 32 chunks. The game needs about 290 for the starts of a chunk alone.

| Part | Try | Before | After | Kept | When to try again |
|---|---|---|---|---|---|
| Starts | Ask for biomes of a column first, for heights only where one fits | not measured | 64 with a border of 8 chunks | yes | |
| Starts | Dig a mineshaft only if a biome of its column allows one. Only its height depends on the pieces | not measured | in the row above | yes | |
| Jigsaw | Turn joints when the pack is read, shuffle numbers instead of joints, only draw where no joint can match, and only draw for an element that has just failed at the same joint | 30% of all time | 6% | yes | |
| Starts | Keep starts in tiles of 8 x 8 chunks. Neighbouring areas share their border, which is 1.25 times the area itself | 56 | 19 on a flight over neighbouring squares | yes | |
| Beard | Tables for every distance, four floats at once, columns out of reach are never visited | 22 to 30 | 16, or 200 per chunk that is shaped at all | yes | |
| Pack | Pass over each template once, not once per name that is looked up | 0.9 to 1.8 s | not confirmed, the machine was too busy | yes, it is plainly less work | |
| Blocks | Turn the chunk into the template instead of every block into the world | 209 per chunk with a trial chamber | 130 | yes | |
| Ready | Draw the places of the rings at once, look for the biome of one only when somebody comes near | a thread is ready after 4.4 s | 1 ms | yes | |
| Ready | Pass over the document once for its entries, not once for every entry that is asked for | 3.0 s to read a pack | 1.3 s | yes | |
| Ready | Keep marks and tags as sets, and the place of each state in its block | 1.3 s | 1.2 s, not confirmed | yes, it is plainly less work | |
| Rare | Let the game's own pieces build, with a copy of each chunk they read and one call per block they set. A quarter of the time is ours, the rest is the game's own code | the game: 0.4 to 22 ms per chunk, cold | 0.4 stronghold, 0.7 fortress, 8 to 12 monument (ms, best of 20) | yes | A piece that is common |
| Rare | Let the game lay out fortresses, strongholds, end cities and mansions, once for all threads and one at a time, because their rooms are lists in its code | not measured apart | 2.0, 2.1, 11.8 and 31 ms each. Spread over all chunks about 1 in the Nether (0.4 fortresses per 729 chunks), at most 6 in the End (33 cities in 60,696 chunks), under 1 in the Overworld | yes, it is not our data | |

Placing blocks, per chunk that a structure reaches, game and engine: trial chambers 1,166 and 130, bastions 2,162 and 424, ancient cities 408 and 75, villages 125 to 209 and 7 to 16. The first use of a template is not in these numbers; it is read then.

Mineshafts: 38 per chunk they reach, best of 20 rounds, 40 chunks; 92 as a mean over 2,407 chunks built once each. The game needed 530 there. The 1,250 to 1,950 of an earlier run came from the first chunks of a process.

What a pack costs, from what the host asks the game to the first question a thread can answer, fresh process, files of the shelf already there: 134 ms for one dimension and 146 for three (median of 11, slowest 207 and 224, load 50 on 20 cores). Before: 1.2 s in the engine for each dimension after 4 to 10 s in Java.

| Where the time went | Before | After |
|---|---|---|
| Java writes 1,511 templates and asks about 37,840 states | 4 to 10 s | 0, they lie in a file of 27 MB |
| Engine passes over 56 MB of tags | 0.15 s and more | 0: only sizes and joints are read, blocks of a template when somebody builds with it |
| Table of how blocks answer their neighbours | 0.6 s | 10 ms, the answers come from the game (`terrain.asked`) |
| Codecs of 245 pools and 52 structures in a cold Java | 100 ms | 0, kept in a second file, the same for all dimensions |
| One codec call for every climate point (7,595) instead of every biome | 500 ms in the Overworld | 30 ms |

Tried and dropped: taking the block states out of an `Option` behind a view. It copied them for every element of every pool, 8 s for a pack.

What limits it now: a third is the noise under the few chunks whose heights are asked for, a quarter the sums of the beard.

Ideas not tried:
- Heights of single columns instead of whole chunks. About 60 chunks of noise per 1,024 chunks are computed only for them. Villages ask for five columns or more in most of their chunks, so at most a third of that goes away.
- The beard only where the noise is near zero. The noise stage would have to ask for it by cell.
