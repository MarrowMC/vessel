#!/usr/bin/env python3
"""DEMONSTRATION ONLY. Compares finished chunks of real 26.4.1 servers, part by part.

    JAVA_HOME=<JDK 25> python3 terrain/handover/compare.py LAUNCHER WORK WAY [--seed N] [--in DIMENSION] [--size N] [--cpus LIST] [-- JVM...]

LAUNCHER is a Prism Launcher folder that has downloaded 26.4.1, WORK a folder that does not exist yet.
WAY says how the server under test gets its chunks:

    direct   from native memory straight to live chunks
    disk     from native memory in place of the disk
    plain    it generates them itself. With `-- -javaagent:...` this tests any other engine.

One plain server generates a square of chunks, writes it in the native layout and saves it. First the server under test
must hold exactly the same chunks. Then two plain servers load that save and all three do the same: tick, run 200 ticks,
save, load again. The two plain ones differ from each other too, because the game starts chunks in the order of a hash
set, and fluids and what falls into them follow that order. So their difference is the measure: the server under test
may differ from the first in as many chunks as the second does, and a few by chance (5 in 1,000).

The game is frozen while chunks load, so all start at the same tick. Random ticks, spawns and weather are off, because the
game rolls them differently in every run. Ends with 0 only if everything holds.
"""
import argparse
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.dont_write_bytecode = True
sys.path.insert(0, str(HERE.parent))
from prove import class_path  # noqa: E402

RULES = ["random_tick_speed 0", "spawn_mobs false", "advance_weather false", "advance_time false", "spawner_blocks_work false"]
WAYS = {
    "plain": "live {x} {z} {all}",
    "disk": "disk {region}",
    "direct": "direct {region}",
}


def build(game: str, work: Path) -> Path:
    java = Path(os.environ["JAVA_HOME"]) / "bin"
    tool, opened, classes, jar = (work / n for n in ("tool", "opened", "classes", "handover.jar"))
    # The agent opens private parts of the game. javac has to see them opened too.
    subprocess.run([java / "javac", "-nowarn", "-d", tool, "-cp", game, HERE / "Agent.java", HERE / "Probe.java", HERE / "Timeline.java"], check=True)
    subprocess.run([java / "java", "-cp", f"{tool}{os.pathsep}{game}", "Agent", opened], check=True)
    subprocess.run([java / "javac", "-nowarn", "-Xlint:-unchecked", "-d", classes, "-cp", f"{opened}{os.pathsep}{game}", *HERE.glob("*.java")], check=True)
    manifest = work / "manifest"
    manifest.write_text("Premain-Class: Agent\n")
    subprocess.run([java / "jar", "cfm", jar, manifest, "-C", classes, "."], check=True)
    return jar


class Server:
    def __init__(self, folder: Path, seed: int, game: str, jar: Path, cpus: str | None):
        self.folder, self.game, self.jar, self.cpus = folder, game, jar, cpus
        folder.mkdir()
        (folder / "eula.txt").write_text("eula=true\n")
        (folder / "server.properties").write_text(
            f"level-seed={seed}\nonline-mode=false\nserver-port=0\nview-distance=4\nmax-tick-time=-1\n"
            "pause-when-empty-seconds=0\nenable-status=false\n")

    def run(self, script: list[str], jvm: list[str] = []) -> None:
        pin = ["taskset", "-c", self.cpus] if self.cpus else []
        command = [*pin, f"{os.environ['JAVA_HOME']}/bin/java", "-Xmx6g", *jvm, f"-javaagent:{self.jar}", "--enable-native-access=ALL-UNNAMED",
                   "--sun-misc-unsafe-memory-access=allow", "-Dhandover.script=" + ";".join(script), "-cp", self.game,
                   "net.minecraft.server.Main", "--nogui"]
        log = self.folder / "out.txt"
        with log.open("a") as out:
            code = subprocess.run(command, cwd=self.folder, stdin=subprocess.DEVNULL, stdout=out, stderr=subprocess.STDOUT).returncode
        text = log.read_text()
        if code != 0 or "/ERROR]" in text or "Exception" in text:
            sys.exit(f"{self.folder.name} failed, see {log}")
        for line in text.splitlines():
            if line.startswith("measured") and "tick" in line or line.startswith(("settle:", "saving:")):
                print(f"{self.folder.name}: {line}")


def read(file: Path) -> tuple[list[str], dict]:
    head, *lines = [l.split() for l in file.read_text().splitlines()]
    return head[2:], {(l[0], l[1]): l[2:] for l in lines}


def differences(a: Path, b: Path) -> dict[str, int]:
    """For each part the number of chunks that differ. Chunks of only one side count in every part."""
    parts, left = read(a)
    _, right = read(b)
    if not left:
        sys.exit(f"{a} is empty")
    alone = len(left.keys() ^ right.keys())
    return {p: alone + sum(left[k][i] != right[k][i] for k in left.keys() & right.keys()) for i, p in enumerate(parts)}


def wrong_light(server: Server) -> list[int]:
    """How many blocks have another light than the game works out from a clean start, sky and block after each other."""
    return [int(n) for n in re.findall(r"relight .*?: (\d+) blocks wrong", (server.folder / "out.txt").read_text(), re.M)]


# What the game itself loses when it saves and loads: dark sky light sections come back too bright, enlarged boxes of
# jigsaw pieces come back small. Two plain servers lose the same, so only `fresh` and `relight` can judge these parts.
LOST_ON_DISK = {"sky", "structures"}


def main() -> None:
    split = sys.argv.index("--") if "--" in sys.argv else len(sys.argv)
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("launcher", type=Path)
    p.add_argument("work", type=Path)
    p.add_argument("way", choices=WAYS)
    p.add_argument("--seed", type=int, default=120265299357559)
    p.add_argument("--in", dest="dimension", default="minecraft:overworld")
    p.add_argument("--at", type=int, nargs=2, default=(1000, -700), metavar=("X", "Z"))
    p.add_argument("--size", type=int, default=40, help="side of the generated square, in chunks")
    p.add_argument("--cpus")
    p.add_argument("--engine", type=Path, metavar="LIBRARY", help="with `direct`: the engine shortens the lists for the first tick and saves what arrives")
    o = p.parse_args(sys.argv[1:split])
    o.work.mkdir(parents=True)
    work, (x, z), size = o.work.resolve(), o.at, o.size
    game = class_path(o.launcher.resolve())
    jar = build(game, work)

    quiet = ["say tick freeze", f"in {o.dimension}", *(f"say gamerule {r}" for r in RULES)]
    # Light is final one chunk inside the square; a live chunk needs its neighbours, and live chunks reach two
    # further than ticking ones.
    region, seen = work / "chunks.region", f"{x + 2} {z + 2} {size - 4}"
    relight = f"relight {x + 3} {z + 3} {size - 6}"

    def dump(name: str, when: str) -> str:
        return f"dump {seen} {work}/{name}.{when}"

    def life(name: str, save: str = "save") -> list[str]:
        # Somebody builds something. It must be there after loading, too.
        built = [f"say setblock {(x + i) * 16 + 8} 200 {(z + i) * 16 + 8} chest" for i in range(4, size - 4)]
        return [f"tick {x + 4} {z + 4} {size - 8}", dump(name, "loaded"), relight, *built, "empty", "step 200", dump(name, "ticked"), save, "stop"]

    def again(name: str) -> list[str]:
        return ["say tick freeze", f"in {o.dimension}", f"tick {x + 4} {z + 4} {size - 8}", dump(name, "reloaded"), "stop"]

    def server(name: str) -> Server:
        return Server(work / name, o.seed, game, jar, o.cpus)

    maker, tested = server("maker"), server("tested")
    maker.run([*quiet, f"live {x} {z} {size}", dump("maker", "fresh"), relight, f"capture {x + 1} {z + 1} {size - 2} {region}", "save", "stop"],
              ["-Dhandover.capture=yes"])
    engine, arrives, save = [], region, "save"
    if o.engine:
        arrives, save = work / "short.region", "flush"
        checked = server("checked")
        checked.run([*quiet, f"settle {o.engine.resolve()} {region} {arrives}", f"direct {region}", f"live {seen}",
                     f"unsettled {x + 4} {z + 4} {size - 8} {region} {arrives}", "stop"])
        engine = [f"saver {o.engine.resolve()}"]
    way = WAYS[o.way].format(x=x, z=z, all=size, region=arrives)
    tested.run([*quiet, *engine, way, f"live {seen}", dump("tested", "fresh"), *(f"saved {seen}" for _ in engine), *life("tested", save)], sys.argv[split + 1:])
    tested.run(again("tested"))
    for name in ("plain1", "plain2"):
        plain = server(name)
        shutil.copytree(maker.folder / "world", plain.folder / "world")
        plain.run([*quiet, *life(name)])
        plain.run(again(name))

    fresh = differences(work / "maker.fresh", work / "tested.fresh")
    lost = set(LOST_ON_DISK)
    if o.engine:
        # The lists for the first tick are shorter on purpose; `unsettled` has looked at what is missing.
        fresh["fluidchecks"] = 0
        lost.add("fluidchecks")
    light = {n: wrong_light(s) for n, s in (("maker", maker), ("tested", tested), ("plain", plain))}
    ok = not any(fresh.values()) and not any(light["tested"])
    print(f"blocks with wrong light, sky and block: {light}")
    print(f"{'chunks that differ':20}{'fresh':>8}" + "".join(f"{w:>22}" for w in ("loaded", "ticked", "reloaded")))
    print(f"{'':20}{'tested':>8}" + f"{'plain':>11}{'tested':>11}" * 3)
    later = [(differences(work / f"plain1.{w}", work / f"plain2.{w}"), differences(work / f"plain1.{w}", work / f"tested.{w}"))
             for w in ("loaded", "ticked", "reloaded")]
    chance = (size - 4) ** 2 // 200
    for part in fresh:
        print(f"{part:20}{fresh[part]:8}" + "".join(f"{plain[part]:11}{ours[part]:11}" for plain, ours in later))
        ok = ok and all(ours[part] <= plain[part] + chance or part in lost for plain, ours in later)
    print("holds" if ok else "DOES NOT HOLD")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
