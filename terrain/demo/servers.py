#!/usr/bin/env python3
"""DEMONSTRATION ONLY. Runs real 26.4.1 servers with and without the engine inside the game's own pipeline.

    JAVA_HOME=<JDK 25> python3 terrain/demo/servers.py equal LAUNCHER WORK [--seed N ...] [--squares N] [options]
    JAVA_HOME=<JDK 25> python3 terrain/demo/servers.py speed LAUNCHER WORK [--rounds N] [--side N] [options]

LAUNCHER is a Prism Launcher folder that has downloaded 26.4.1, WORK a folder that does not exist yet.

equal  makes the same squares of 16 x 16 chunks, with the rim they need, in all three dimensions once without and once
       with the engine. For every chunk both must have the same blocks, flow marks, biome of every block, height maps
       and section flags at the end of the terrain step, just before decoration. Ends with 0 only if all are equal and
       the engine made every chunk.
speed  keeps one server of each kind running and lets them make far apart squares in turn, first the one, then the
       other. Reports the CPU time of the whole process, compiler and garbage collector included, for each finished
       chunk. Rounds before the middle only warm up. Says what else kept the pinned cores busy.
"""
import argparse
import os
import re
import statistics
import subprocess
import sys
import threading
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
from prove import build, class_path, proofs  # noqa: E402

DIMENSIONS = ["overworld", "the_nether", "the_end"]
TICK = os.sysconf("SC_CLK_TCK")
KINDS = {"game": ["-Dvessel.off=true"], "noise": ["-Dvessel.noiseOnly=true"], "engine": []}


def agent(game: str, work: Path) -> Path:
    java = Path(os.environ["JAVA_HOME"]) / "bin"
    classes, manifest, jar = work / "classes", work / "manifest", work / "agent.jar"
    subprocess.run([java / "javac", "-nowarn", "-d", classes, "-cp", game, *proofs(), *HERE.glob("*.java")], check=True)
    manifest.write_text("Premain-Class: Agent\n")
    subprocess.run([java / "jar", "cfm", jar, manifest, "-C", classes, "."], check=True)
    return jar


class Server:
    def __init__(self, folder: Path, seed: int, game: str, options: list[str], cpus: str | None):
        folder.mkdir()
        (folder / "eula.txt").write_text("eula=true\n")
        (folder / "server.properties").write_text(
            f"level-seed={seed}\nonline-mode=false\nserver-port=0\nview-distance=4\nsimulation-distance=4\nmax-tick-time=-1\n"
            "pause-when-empty-seconds=0\nsync-chunk-writes=false\nenable-status=false\n")
        self.name, self.lines = folder.name, []
        pin = ["taskset", "-c", cpus] if cpus else []
        self.process = subprocess.Popen(
            [*pin, f"{os.environ['JAVA_HOME']}/bin/java", "-Xmx6g", *options, "-cp", game, "net.minecraft.server.Main", "--nogui"],
            cwd=folder, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self) -> None:
        for line in self.process.stdout:
            self.lines.append(line)

    def wait(self, pattern: str, start: int = 0, seconds: float = 900) -> int:
        end, i = time.time() + seconds, start
        while time.time() < end:
            while i < len(self.lines):
                if re.search(pattern, self.lines[i]):
                    return i
                i += 1
            if self.process.poll() is not None:
                break
            time.sleep(0.005)
        self.process.kill()
        sys.exit(f"{self.name}: no '{pattern}'\n{''.join(self.lines[-25:])}")

    def say(self, command: str) -> None:
        self.process.stdin.write(command + "\n")
        self.process.stdin.flush()

    def make(self, dimension: str, x: int, z: int, side: int) -> None:
        """Makes `side` x `side` squares of 16 x 16 chunks from chunk (x, z) on, and waits until all are live."""
        there, tag = [], f"{dimension}_{x}_{z}"
        for i in range(side):
            for j in range(side):
                a, b = (x + 16 * i) * 16, (z + 16 * j) * 16
                self.say(f"execute in minecraft:{dimension} run forceload add {a} {b} {a + 255} {b + 255}")
                there += [f"if loaded {p} 0 {q}" for p in (a, a + 128, a + 255) for q in (b, b + 128, b + 255)]
        for n in range(1 << 30):
            start = len(self.lines)
            self.say(f"execute in minecraft:{dimension} {' '.join(there)} run say ready_{tag}")
            self.say(f"say asked_{tag}_{n}_")
            end = self.wait(f"asked_{tag}_{n}_", start)
            if any(f"ready_{tag}" in line for line in self.lines[start:end + 1]):
                return
            time.sleep(0.02)

    def drop(self, x: int, z: int, side: int) -> None:
        for i in range(side):
            for j in range(side):
                a, b = (x + 16 * i) * 16, (z + 16 * j) * 16
                self.say(f"forceload remove {a} {b} {a + 255} {b + 255}")

    def cpu(self) -> float:
        fields = Path(f"/proc/{self.process.pid}/stat").read_text().rsplit(")", 1)[1].split()
        return (int(fields[11]) + int(fields[12])) / TICK

    def stop(self) -> list[str]:
        """Ends the server. Returns what the demonstration reported."""
        self.say("stop")
        self.process.wait(300)
        time.sleep(0.2)
        # The plain game writes errors of its own, about spawners it cannot read back.
        bad = [line for line in self.lines if "xception" in line or "/ERROR]" in line and "mob spawner" not in line]
        if bad:
            sys.exit(f"{self.name} failed: {''.join(bad[:20])}")
        return [line.strip() for line in self.lines if "[vessel demo]" in line]


def equal(o: argparse.Namespace, game: str, options: list[str], work: Path) -> bool:
    ok = True
    for seed in o.seed:
        seen = {}
        for kind in ("game", "engine"):
            hashes = work / f"{kind}.{seed}.hashes"
            server = Server(work / f"{kind}.{seed}", seed, game, [*options, *KINDS[kind], f"-Dvessel.hashes={hashes}"], o.cpus)
            server.wait(r"Done \(")
            for d, dimension in enumerate(DIMENSIONS):
                for k in range(o.squares):
                    # The game may give two dimensions the same height, so no two get the same chunks.
                    server.make(dimension, 500 + 60 * k + 3000 * d, -700 + 100 * k, 1)
            report = server.stop()
            print(f"{kind}, seed {seed}:", *report, sep="\n  ", flush=True)
            seen[kind] = {tuple(f[:3]): f[3:] for f in (line.split() for line in hashes.read_text().splitlines())}
        left = re.search(r"left (\{.*?\}); noise stage only by the engine (\d+), by the game (\d+)", "".join(report))
        ok = ok and left.groups() == ("{}", "0", "0")
        plain, ours = seen["game"], seen["engine"]
        both = plain.keys() & ours.keys()
        for d, dimension in enumerate(DIMENSIONS):
            # Around the spawn there are Overworld chunks at small coordinates.
            here = [k for k in both if (int(k[1]) + 1000) // 3000 == d]
            wrong = [sum(plain[k][part] != ours[k][part] for k in here) for part in range(3)]
            print(f"seed {seed} {dimension}: {len(here)} chunks in both, differ in blocks {wrong[0]}, biomes {wrong[1]}, height maps {wrong[2]}", flush=True)
            ok = ok and not any(wrong) and len(here) >= 500 * o.squares
        ok = ok and len(both) >= 0.98 * max(len(plain), len(ours))
    print("equal" if ok else "NOT EQUAL")
    return ok


def busy(cpus: str | None) -> float:
    """CPU seconds that the pinned cores have worked for anybody."""
    wanted = None
    if cpus:
        wanted = {f"cpu{c}" for part in cpus.split(",") for c in range(int(part.split("-")[0]), int(part.split("-")[-1]) + 1)}
    total = 0
    for line in Path("/proc/stat").read_text().splitlines():
        name, *fields = line.split()
        if name.startswith("cpu") and name != "cpu" and (wanted is None or name in wanted):
            total += sum(map(int, fields[:3])) + sum(map(int, fields[5:8]))
    return total / TICK


def speed(o: argparse.Namespace, game: str, options: list[str], work: Path) -> bool:
    kinds = o.kinds.split(",")
    servers = {kind: Server(work / kind, o.seed[0], game, [*options, *KINDS[kind]], o.cpus) for kind in kinds}
    for server in servers.values():
        server.wait(r"Done \(")
    chunks = (16 * o.side) ** 2
    measured = {kind: [] for kind in kinds}
    for k in range(o.rounds):
        for kind in kinds if k % 2 == 0 else kinds[::-1]:
            time.sleep(1.5)
            server = servers[kind]
            x, z = 2000 + k * (16 * o.side + 40), 3000
            wall, cpu, all_of_us = time.time(), {s: servers[s].cpu() for s in kinds}, busy(o.cpus)
            server.make("overworld", x, z, o.side)
            wall = time.time() - wall
            mine = server.cpu() - cpu[kind]
            ours = sum(servers[s].cpu() - cpu[s] for s in kinds)
            other = (busy(o.cpus) - all_of_us - ours) / wall
            server.drop(x, z, o.side)
            measured[kind].append((mine * 1000 / chunks, chunks / wall))
            print(f"round {k} {kind:7} {mine * 1000 / chunks:6.2f} ms CPU per finished chunk, {chunks / wall:6.0f} chunks/s, others used {other:.1f} of the pinned cores", flush=True)
    for kind in kinds:
        print(f"{kind}:", *servers[kind].stop(), sep="\n  ")
    print(f"load average {os.getloadavg()}, squares of {16 * o.side} x {16 * o.side} chunks, cores {o.cpus}, rounds {o.rounds // 2} to {o.rounds - 1}")
    for kind in kinds:
        late = measured[kind][o.rounds // 2:]
        for i, what in enumerate(("ms CPU per finished chunk", "chunks/s")):
            values = [m[i] for m in late]
            print(f"{kind:7} {what}: median {statistics.median(values):.2f} [{min(values):.2f} .. {max(values):.2f}]")
    return True


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("what", choices=["equal", "speed"])
    p.add_argument("launcher", type=Path)
    p.add_argument("work", type=Path)
    p.add_argument("--seed", type=int, nargs="+", default=[120265299357559, -4172144997902289642])
    p.add_argument("--squares", type=int, default=6, help="squares per dimension; each makes the terrain of about 530 chunks")
    p.add_argument("--rounds", type=int, default=12)
    p.add_argument("--side", type=int, default=2, help="side of a round in squares of 16 x 16 chunks")
    p.add_argument("--kinds", default="game,engine", help="game, noise and engine, by commas")
    p.add_argument("--cpus")
    p.add_argument("--library", type=Path, help="an engine that is built already")
    o = p.parse_args()
    o.work.mkdir(parents=True)
    work = o.work.resolve()
    game = class_path(o.launcher.resolve())
    library = o.library.resolve() if o.library else build(HERE.parent, work / "terrain.so")
    options = [f"-javaagent:{agent(game, work)}", "--enable-native-access=ALL-UNNAMED", f"-Dvessel.library={library}"]
    sys.exit(0 if {"equal": equal, "speed": speed}[o.what](o, game, options, work) else 1)


if __name__ == "__main__":
    main()
