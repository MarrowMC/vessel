#!/usr/bin/env python3
"""DEMONSTRATION ONLY. Breaks every connection between engine and game on purpose and checks that the comparisons notice.

    JAVA_HOME=<JDK 25> python3 terrain/demo/breaks.py LAUNCHER [server | region | repeat | failures] [--cpus LIST]

LAUNCHER as in `terrain/prove.py`. Works on a copy of the sources. `server` breaks the way through the game's own pipeline
(`servers.py equal`, two minutes each), and the others the way in whole regions, about a minute each: `region` what is in a chunk
(`RegionProof`), `repeat` that it is the same on any threads and any way (`Repeat`), and `failures` what happens when something goes
wrong (`Failures`).
"""
import os
import random
import signal
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
from prove import copy_sources  # noqa: E402

# A comparison that takes longer hangs, and that is noticed, too.
PATIENCE = 900

# What is wrong afterwards, the file, the text that is changed, what it becomes, and where `Repeat` must look for it.
SERVER = [
    ("fluids that must flow are forgotten", "demo/Whole.java", "chunk.markPosForPostProcessing(at.set(", "at.set(at.set("),
    ("height maps are one block too low", "demo/Whole.java", "base + h)", "base + h - 1)"),
    ("biomes for the rules come from one cell further", "demo/Whole.java", "chunk.getPos().x() * 4 - 1", "chunk.getPos().x() * 4"),
    ("caves of the chunk beside", "demo/Caves.java", "((x - sx) * SIDE + z - sz)", "((z - sz) * SIDE + x - sx)"),
]
REGION = [
    ("caves of the chunk beside", "src/region.blood", "((i / PIECES * LAND + k / LAND) * CAVES + i % PIECES * LAND + k % LAND)", "((i % PIECES * LAND + k % LAND) * CAVES + i / PIECES * LAND + k / LAND)"),
    ("cells beside a chunk are those of the chunk", "src/region.blood", "(k / LAND + ((qx + 3) >> 2),", "(k / LAND + 1,"),
    ("rows of three bits lose what does not fit", "src/record.blood", "word = if used == 0 { 0 } else { x >> ((16 - used) * bits).to_u32() }", "word = 0"),
    ("the open sky begins one block lower", "src/record.blood", "(stops[i] - 15)", "(stops[i] - 16)"),
    ("random ticks of fluids are not counted", "src/record.blood", "for b in 0..4u64 { if (known", "for b in 0..3u64 { if (known"),
    ("light of the chunk beside", "src/region.blood", "let first = (a * nj + c).to_u64()", "let first = (c * ni + a).to_u64() % (ni * nj).to_u64()"),
    ("corners of biome cells move too little", "src/zoom.blood", "s[2] * 9", "s[2] * 8"),
    ("a chunk does not wait for the one before it", "src/plan.blood", "if turn(x + dx, z + dz) < turn(x, z) && p.stage[c] != DONE { return }", "if dx < -9 { return }"),
    ("the ground does not know structures", "src/region.blood", "if shaped { l.shape.view_of() }", "if shaped && x < -1000000 { l.shape.view_of() }"),
    ("folded chunks lose their highest section", "src/plot.blood", "std.num.min(p.top.to_u64() * 16, ny)", "std.num.min(p.top.to_u64() * 16, ny) - 16"),
]
REPEAT = [
    ("pieces of the game remember what they decided on ground that is gone", "handover/Decorator.java", "if (built.add(at.pack())) continue;", "if (built.add(at.pack()) || at.x() > -1000000) continue;", ["90210", "the_nether", "-20", "40"]),
    ("notes of the engine outlive the ground", "src/region.blood", "b.notes.retain() { n => b.plan.is_done(n.cx, n.cz) }", "if fresh { b.notes.clear() }", ["11", "overworld", "-912", "-874"]),
    ("two threads get squares of light with the same chunk", "src/plan.blood", "if p.needs(t, x, z) && p.lent[p.at(x, z)] { return false }", "if p.needs(t, x, z) && x < -1000000 { return false }", ["11", "overworld", "300", "-198"]),
]
FAILURES = [
    ("a closed saver keeps its number", "src/save_abi.blood", "{ terrain.abi.shut<terrain.save.Saver>(handle) }", "{ if std.hot.try_box_take<terrain.save.Saver>(handle) is .Some(_) { 1 } else { terrain.abi.INVALID } }"),
    ("a closed program is only taken out of its place", "src/abi.blood", "{ let (lease, p) = move held; std.hot.box_retire(move lease); Shared.release(move p); 1 }",
     "{ let (lease, p) = move held; std.hot.box_restore(move lease, move p); if std.hot.try_box_take<Shared<terrain.Program>>(handle) is .Some(q) { Shared.release(move q) }; 1 }"),
    ("nobody asks whether a world fits", "src/region_abi.blood", "if !reason.is_empty()", "if reason == \"never\""),
    ("a short list is only noticed inside", "src/region_abi.blood", "{ if out.len() < 4 { return SHORT }; lend", "{ lend"),
    ("nobody hears that a thread has failed", "src/region_abi.blood", "b.broken = true", "b.broken = false"),
    ("a lane that trapped looks busy", "src/region_abi.blood", "match std.hot.try_box_put(handle, Seat.Empty)", "match Option<Seat>.Some(Seat.Empty)"),
    ("threads that wait spin", "src/region.blood", "let _ = h.bell.with() { all => all.acquire_timeout(1, std.time.millis(NAP)) }", ""),
    ("each change of world takes new memory", "proof/Room.java", "all.byteSize() < bytes", "all.byteSize() != bytes"),
    ("regions are mapped for ever", "handover/Region.java", "Arena.ofAuto()", "Arena.global()"),
]


def main() -> None:
    arguments = sys.argv[1:]
    cpus = []
    if "--cpus" in arguments:
        i = arguments.index("--cpus")
        cpus = arguments[i:i + 2]
        del arguments[i:i + 2]
    if len(arguments) not in (1, 2):
        sys.exit(__doc__)
    launcher, wanted = Path(arguments[0]).resolve(), arguments[1] if len(arguments) == 2 else ""
    missed = []
    with tempfile.TemporaryDirectory(prefix="vessel-breaks-") as scratch:
        for group, breaks in (("server", SERVER), ("region", REGION), ("repeat", REPEAT), ("failures", FAILURES)):
            if wanted not in ("", group):
                continue
            for i, (what, file, old, new, *place) in enumerate(breaks):
                folder = Path(scratch) / f"{group}{i}"
                copy = folder / "terrain"
                copy_sources(copy)
                source = copy / file
                text = source.read_text()
                if text.count(old) != 1:
                    sys.exit(f"cannot break '{what}': its text is there {text.count(old)} times")
                source.write_text(text.replace(old, new))
                port = str(random.randrange(20000, 29000))
                # A seed, a dimension and a place where it matters.
                seed, dimension, x, z = place[0] if place else ("90210", "the_nether", "-20", "40")
                command = {
                    "server": ["demo/servers.py", "equal", launcher, folder / "work", "--seed", "120265299357559", "--squares", "1"],
                    "region": ["demo/region/run.py", launcher, "RegionProof", "90210", port, "9", "3"],
                    "repeat": ["demo/region/run.py", launcher, "Repeat", seed, port, "14", "1,8", dimension, "8", "300", x, z],
                    "failures": ["demo/region/run.py", launcher, "Failures", "90210", port],
                }[group]
                run = subprocess.Popen([sys.executable, copy / command[0], *command[1:], *cpus], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, start_new_session=True)
                try:
                    output = run.communicate(timeout=PATIENCE)[0]
                except subprocess.TimeoutExpired:
                    # Only the server that was started here, and what started it.
                    os.killpg(run.pid, signal.SIGKILL)
                    output = run.communicate()[0] + "\nWRONG: it does not come to an end"
                said = [line for line in output.splitlines() if "WRONG" in line or "DIFFER" in line or "trap:" in line or "differ in" in line and ", 0, " not in line]
                noticed = run.returncode != 0 and bool(said)
                print(f"{'noticed' if noticed else 'MISSED '}  {what}: {'; '.join(said)[:220] or output[-300:]}", flush=True)
                if not noticed:
                    missed.append(what)
    sys.exit(f"{len(missed)} breaks were not noticed" if missed else 0)


if __name__ == "__main__":
    main()
