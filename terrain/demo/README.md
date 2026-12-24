# Demonstrations in a real server

DEMONSTRATION ONLY. Two ways to put the engine into a real 26.4.1 server, through throwaway Java agents. Nothing here ships as it is.

## 1. Inside the game's own pipeline

The game keeps its chunk stages; three of them are answered by the engine: noise biomes, biomes of blocks, and the whole terrain step with aquifers, ores, material rules, carvers and height maps. `Agent.java` lists the five patched classes, `Whole.java` makes a chunk, `Caves.java` shares the carvers between the game's threads.

```sh
JAVA_HOME=<JDK 25> python3 terrain/demo/servers.py equal <Prism folder> <new folder>
JAVA_HOME=<JDK 25> python3 terrain/demo/servers.py speed <Prism folder> <new folder> --kinds game,noise,engine --cpus 14-16
```

`equal` compares all that decoration starts from: every block, flow mark, biome of a block, height map and section flag. The counters it prints must say that the game made no chunk itself.

What is missing before this can ship:

- **Hooks of Marrow** in place of `Agent.java`: five methods that may answer instead of the game, and one after `ChunkMap.<init>`.
- **Nothing measured with other mods.** A mod that changes `buildTerrain`, `NoiseChunk`, material rules or carvers in Java is not seen. The engine reads data packs, not code. So the hook must step back if another mod touches these classes.
- **Level close.** Programs, workers and marks are never freed here. A shipped version frees them when the level is closed and no thread is inside.
- **A check on the user's machine**: a few chunks against the game's own classes at the first start with a new version, pack set or processor. x86 was never run on a real processor.
- **The older way through `Hooks.begin`** (noise stage only) stays for dimensions whose rules are refused.

## 2. Whole regions

`region/Crew.java` lets threads of the host make finished chunks outside the pipeline, those that are needed most first. The engine does everything from the seed to the record (`terrain/src/region.blood`): land, structures, features, light, block entities. Where it comes to something that it does not know, the thread that met it lets the game's own code do that one step in the engine's world, and goes on. The handover brings the chunks in as they come. Half decorated chunks at the rim stay for the next plan.

```sh
JAVA_HOME=<JDK 25> python3 terrain/demo/region/run.py <Prism folder> RegionProof 90210 26144 18 3
JAVA_HOME=<JDK 25> python3 terrain/demo/region/run.py <Prism folder> RegionSpeed 120265299357559 26145 overworld 32 3 10 --cpus 14-16
JAVA_HOME=<JDK 25> python3 terrain/demo/region/run.py <Prism folder> Arrival 120265299357559 26146 3 12 3 20 --cpus 14-16
```

| Program | Says |
|---|---|
| `RegionProof` | Whether finished chunks are the game's: blocks, light, biomes, heights, ticks, structures, block entities, what lives there |
| `Repeat` | Whether the same chunks come out on any number of threads, on any way of the player, and after they were forgotten: every byte |
| `Failures` | What happens when something goes wrong: closed handles, worlds that do not fit, threads that fail or wait, memory |
| `RegionSpeed` | What each step costs for a finished chunk |
| `Arrival` | How long a player waits after a jump and after joining, and how fast new chunks reach one in flight |

What the game says about its blocks is asked when a level opens, which takes more than a minute of processor time (`life/README.md`). VESSEL_ASKED names a folder where the answers stay.

What is missing: animals of new chunks (the spawn step needs light, and the light arrives with the region), chunks beside old terrain, and a check whether a chunk is on disk already.

Facts found on the way:

- **A cat in a village asks the running world, not the chunks at hand**, which structure it stands in (`Cat.finalizeSpawn`). The world then begins to make that chunk itself. `RegionAgent` answers for it.
- **The game makes three rings of chunks beyond the view**: one more than the player sees, the next because water at the edge looks into it, and the third because that one needs neighbours with light. If a region ends earlier, the game makes chunks there itself, and when those arrive with the next region the light engine counts them twice and dies.

- **A thread of the game that waits for a `CompletableFuture` begins with another chunk meanwhile**, in the same buffers of the thread. That spoiled 48 of 20,786 chunks until `Caves.java` waited in another way.
- **A piece of a structure remembers what its first chunk decided**, such as a chest or how high it stands. Whoever forgets the ground and makes it again must forget that, too, and exactly for the pieces and chunks that are made again. Two rare differences came from that.
- **Fortresses, strongholds and end cities are counted in fields that all threads share.** Two that begin at the same moment come out wrong, in the plain game as well: 23 of 6,000 with two threads. That is probably what once made 4 chunks of the Nether differ in one of 45 runs. `StartMaker` lets one thread at a time lay them out.
- **The number of a monster, how strong it is, and the order of its attributes** come from no seed. `Repeat` runs with a fixed one.

`breaks.py` breaks all these connections on purpose, puts old mistakes back, and checks that the comparisons notice.
