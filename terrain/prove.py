#!/usr/bin/env python3
"""Builds the engine and compares it with the real classes of Minecraft 26.4.1.

    JAVA_HOME=<JDK 25> python3 terrain/prove.py LAUNCHER [short | full] [NAME]

LAUNCHER is a Prism Launcher folder that has downloaded 26.4.1: it holds `meta` and `libraries`.
"short" (the default) asks every proof for a little, "full" for as much as we claim, and then breaks the
engine on purpose to see that the proofs notice. NAME runs only the checks that have it in their name.
The reference comes from the user's own game while the proof runs; nothing of it is kept. Ends with 0
only if every check holds.
"""
import atexit
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
VERSION = "26.4.1"
ENDS = "chorus.*|end_.*"
NETHERS = ("glowstone.*|weeping.*|twisting.*|crimson.*|warped.*|nether_sprouts|basalt.*|blackstone.*|delta|(small|large)_basalt.*"
           "|patch_(soul_)?fire|patch_crimson_roots|spring_.*|.*mushroom_(nether|normal)")
# Without structures every chunk can be compared: the engine leaves those with a structure to the game.
BARE = "-Dstructures=false"


def class_path(launcher: Path) -> str:
    meta = json.loads((launcher / "meta/net.minecraft" / f"{VERSION}.json").read_text())

    def jar(entry: dict) -> Path:
        group, name, version, *rest = entry["name"].split(":")
        file = "-".join([name, version, *rest]) + ".jar"
        return launcher / "libraries" / group.replace(".", "/") / name / version / file

    game = jar(meta["mainJar"])
    if not game.exists():
        sys.exit(f"{game} is missing: start {VERSION} once in the launcher")
    # Libraries for other systems are not downloaded.
    return os.pathsep.join(str(p) for p in [game, *map(jar, meta["libraries"])] if p.exists())


def build(package: Path, library: Path) -> Path:
    subprocess.run(["blood", "build", "terrain", "--emit", "cdylib", "--opt", "3", "-o", library], cwd=package, check=True)
    return library


def copy_sources(target: Path, *without: str) -> None:
    """Copies the package to break it there: with the packages it has fetched, and without the compiler's own store."""
    def unwanted(folder: str, names: list[str]) -> set[str]:
        return {n for n in names if n in ("__pycache__", *without) or (Path(folder).name == ".blood" and n != "pkgs")}
    shutil.copytree(HERE, target, ignore=unwanted)


def proofs() -> list[Path]:
    """What compiles against the game as it is. The handover needs it with all its parts opened, except for these."""
    handover = [HERE / "handover" / f"{name}.java" for name in ("AtHand", "Decorator", "GameLists", "Shelf", "StartMaker")]
    return [*HERE.glob("proof/*.java"), *HERE.glob("life/*.java"), *handover]


def compile_java(launcher: Path, classes: Path) -> str:
    """Compiles all proofs. Returns the class path to run them."""
    path = class_path(launcher)
    subprocess.run([Path(os.environ["JAVA_HOME"]) / "bin/javac", "-nowarn", "-d", classes, "-cp", path, *proofs()], check=True)
    return f"{classes}{os.pathsep}{path}"


def watcher(classes: Path, jar: Path) -> str:
    """Packs the Java agent that tells the proofs when the game places a feature, and gives the game the
    same sine on every machine. Returns the option to load it."""
    manifest = jar.with_suffix(".txt")
    manifest.write_text("Premain-Class: Watch\n")
    subprocess.run([Path(os.environ["JAVA_HOME"]) / "bin/jar", "cfm", jar, manifest, "-C", classes, "."], check=True)
    return f"-javaagent:{jar}"


def answers() -> list[str]:
    """Where what the game says about its blocks is kept, see `life/Asked.java`, and its templates, see `handover/Shelf.java`. Asking takes
    more than a minute, so all that belongs to one run asks once. VESSEL_ASKED names a folder that stays."""
    folder = os.environ.get("VESSEL_ASKED")
    if not folder:
        kept = tempfile.TemporaryDirectory(prefix="vessel-asked-")
        atexit.register(kept.cleanup)
        folder = os.environ["VESSEL_ASKED"] = kept.name
    Path(folder).mkdir(parents=True, exist_ok=True)
    return [f"-Dvessel.asked={folder}", f"-Dvessel.shelves={folder}"]


def java(path: str) -> list:
    # The proof of the light finds the running server through a class of the JDK.
    return [Path(os.environ["JAVA_HOME"]) / "bin/java", "--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow",
            "--add-opens", "java.base/java.lang=ALL-UNNAMED", "-Xmx8g", *answers(), "-cp", path]


def short(library: Path, watch: str) -> dict:
    return {
        "functions": ["Proof", library, "functions"],
        "chunks": ["Proof", library, "chunks", "4"],
        "surface": ["Proof", library, "surface", "4"],
        "light, made-up worlds": ["LightProof", library, "cases"],
        "order of sets": [watch, "FeatureProof", library, "8", "11", "overworld", "sets"],
        "last bits": [watch, "FeatureProof", library, "8", "11", "overworld", "angles"],
        "trees": [watch, "TreeProof", library, "5", "11"],
        "the Overworld, all biomes": [watch, BARE, "DimensionProof", library, "4", "11", "overworld", "biomes", "700", "700"],
        "the Nether": [watch, "DimensionProof", library, "14", "7", "the_nether", "real", "10", "10", "made-up", "-90", "40"],
        "the End": [watch, "DimensionProof", library, "14", "7", "the_end", "real", "-6", "-6", "real", "90", "40"],
        "features, one by one": [watch, "FeatureProof", library, "8", "11", "overworld", "made-up"],
        "structures, starts": ["Starts", library, "16", "60"],
        "structures, starts by many threads": ["Together", "7", "10", "8"],
        "structures, blocks": [watch, "Builds", library, "1", "26144"],
    }


def full(library: Path, watch: str, scratch: Path) -> dict:
    return {
        "functions": ["Proof", library, "functions"],
        "chunks": ["Proof", library, "chunks", "50"],
        "surface": ["Proof", library, "surface", "50"],
        "threads": ["Proof", library, "threads"],
        "structures, starts": ["Starts", library, "82", "60"],
        "structures, all starts by the game": ["-Dvessel.ask=true", "Starts", library, "32", "60"],
        "structures, starts by many threads": ["Together", "7", "60", "8"],
        "structures, blocks": [watch, "Builds", library, "8", "26144"],
        "structures, rare kinds": [watch, "Builds", library, "110", "41", "overworld", "shipwrecks|ocean_ruins|abandoned_camp"],
        "structures, made-up templates": [watch, "-Dodd=true", "Builds", library, "60", "71", "overworld", "shipwrecks|ocean_ruins"],
        "structures, made-up templates in the Nether": [watch, "-Dodd=true", "Builds", library, "120", "73", "the_nether", "nether_fossils"],
        "structures, blocks of another seed": [watch, "Builds", library, "4", "-4172144997902289642"],
        "whole chunks, structures and features": [watch, "Builds", library, "4", "26145", "overworld", ".*", "whole"],
        "light, made-up worlds": ["LightProof", library, "cases"],
        "light, real chunks": ["LightProof", library, "server", "32"],
        "order of sets": [watch, "FeatureProof", library, "8", "11", "overworld", "sets"],
        "last bits": [watch, "FeatureProof", library, "8", "11", "overworld", "angles"],
        "plants": [watch, "FeatureProof", library, "8", "11", "overworld", "plants"],
        "trees": [watch, "TreeProof", library, "40", "11"],
        # A square around each biome of three seeds, then ground with structures and ground nobody has seen.
        "the Overworld, seed 11": [watch, BARE, "DimensionProof", library, "8", "11", "overworld", "biomes", "700", "700"],
        "the Overworld, seed 90210": [watch, BARE, "DimensionProof", library, "8", "90210", "overworld", "biomes", "-900", "700"],
        "the Overworld, a large seed": [watch, BARE, "DimensionProof", library, "8", "-4172144997902289642", "overworld", "biomes", "300", "-1500"],
        "the Overworld, structures": [watch, "DimensionProof", library, "16", "11", "overworld", "real", "30", "50", "real", "-400", "200", "real", "900", "-700"],
        "features of the Overworld, real server": [watch, "FeatureProof", library, "14", "11", "overworld", "server"],
        "features of the Overworld, one by one": [watch, "FeatureProof", library, "16", "11", "overworld", "made-up"],
        "the End, seed 7": [watch, "DimensionProof", library, "32", "7", "the_end", "real", "-16", "-16", "real", "90", "40"],
        "the End, seed 90210": [watch, "DimensionProof", library, "32", "90210", "the_end", "real", "-16", "-16", "real", "-120", "60"],
        "the Nether, seed 7": [watch, "DimensionProof", library, "34", "7", "the_nether", "real", "10", "10"],
        "the Nether, seed 90210": [watch, "DimensionProof", library, "34", "90210", "the_nether", "real", "-200", "60"],
        "the End, made-up ground": [watch, "DimensionProof", library, "16", "7", "the_end", "made-up", "-8", "-8", "made-up", "100", "50"],
        "the Nether, made-up ground": [watch, "DimensionProof", library, "14", "7", "the_nether", "made-up", "10", "10", "made-up", "-90", "40"],
        "features of the End, one by one": [watch, "FeatureProof", library, "12", "12", "the_end", ENDS],
        "features of the Nether, one by one": [watch, "FeatureProof", library, "12", "11", "the_nether", NETHERS],
        # A float holds only every second block beyond 16.7 million, and the game uses some for places.
        "features near the edge of the world, Overworld": [watch, "-Dfar=true", "FeatureProof", library, "24", "21", "overworld", "made-up"],
        "features near the edge of the world, Nether": [watch, "-Dfar=true", "FeatureProof", library, "24", "21", "the_nether", "made-up"],
        "features near the edge of the world, End": [watch, "-Dfar=true", "FeatureProof", library, "24", "21", "the_end", "made-up"],
        # What the plan for features rests on: the game's result is decided by the seed and the order of chunks.
        "order, the game": [watch, "Replay", "watch", library, "90210", "26142", "14", scratch / "order"],
        "order, again": [watch, "Replay", "play", library, "90210", "26143", "14", scratch / "order"],
        # The game with the sine of this machine. What differs is counted and is no failure, see life/README.md.
        "count: the game's own sine": [f"{watch}=own-math", BARE, "DimensionProof", library, "8", "11", "overworld", "biomes", "700", "700"],
    }


def together(form: str, launcher: str, library: Path, scratch: Path) -> dict:
    """The parts put together in a real server, and what the package tests on its own."""
    launcher = Path(launcher).resolve()
    server = [sys.executable, "demo/servers.py", "equal", launcher, scratch / "servers", "--squares", "2", "--library", library]
    side, rounds, threads = ("14", "8", "1,3,16") if form == "full" else ("8", "2", "1,3")

    def regions(*program: str) -> list:
        return [sys.executable, "demo/region/run.py", launcher, *program, "--library", library]

    checks = {
        "regions": regions("RegionProof", "90210", "26144", "18" if form == "full" else "6", "3"),
        # Around fortresses, where the game's own pieces remember what they decided.
        "regions, any threads and any way": regions("Repeat", "90210", "26144", side, threads, "overworld,the_nether,the_end", rounds, "300"),
        "regions, when something goes wrong": regions("Failures", "90210", "26144"),
        # What is too rare or too small for a chunk to show, on noise alone.
        "blood test": ["blood", "test", "."],
    }
    if form == "full":
        # The game's own pipeline with the engine in it, and every break on purpose must be noticed.
        checks |= {"server with the engine": server, "breaks": [sys.executable, "life/breaks.py", launcher]}
    return checks


def main() -> None:
    form = sys.argv[2] if len(sys.argv) > 2 else "short"
    only = sys.argv[3] if len(sys.argv) > 3 else ""
    if len(sys.argv) not in (2, 3, 4) or form not in ("short", "full") or "JAVA_HOME" not in os.environ:
        sys.exit(__doc__)
    failed = []
    with tempfile.TemporaryDirectory(prefix="vessel-terrain-") as folder:
        scratch = Path(folder)
        path = compile_java(Path(sys.argv[1]).resolve(), scratch / "classes")
        library = build(HERE, scratch / "terrain.so")
        watch = watcher(scratch / "classes", scratch / "watch.jar")
        checks = short(library, watch) if form == "short" else full(library, watch, scratch)
        for number, (name, command) in enumerate(checks.items()):
            if only not in name:
                continue
            # The game writes its log and its world into the working directory.
            place = scratch / f"run{number}"
            place.mkdir()
            start = time.monotonic()
            good = subprocess.run([*java(path), *command], cwd=place).returncode == 0 or name.startswith("count")
            print(f"{'HOLDS' if good else 'FAILS'}  {name}, {time.monotonic() - start:.0f} s", flush=True)
            if not good:
                failed.append(name)
        for name, command in together(form, sys.argv[1], library, scratch).items():
            if only in name and subprocess.run(command, cwd=HERE).returncode != 0:
                print(f"FAILS  {name}", flush=True)
                failed.append(name)
    sys.exit(f"FAILED: {', '.join(failed)}" if failed else 0)


if __name__ == "__main__":
    main()
