#!/usr/bin/env python3
"""DEMONSTRATION ONLY. Whole regions from the engine, inside a real 26.4.1 server.

    JAVA_HOME=<JDK 25> python3 terrain/demo/region/run.py LAUNCHER PROGRAM [ARGUMENT...] [--cpus LIST] [--library FILE]

PROGRAM is RegionProof, Repeat, Failures, RegionSpeed or Arrival; what they take is said in their sources, without the library.
Another engine to test is given with --library.
"""
import os
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
TERRAIN = HERE.parent.parent
sys.path.insert(0, str(TERRAIN))
from prove import answers, build, class_path, proofs  # noqa: E402


def compile_region(game: str, work: Path) -> tuple[str, Path]:
    """Compiles handover and demonstration. Returns the class path to run them and the agent."""
    java = Path(os.environ["JAVA_HOME"]) / "bin"
    tool, opened, classes, jar = (work / n for n in ("tool", "opened", "region-classes", "region.jar"))
    handover = TERRAIN / "handover"

    def javac(out: Path, path: str, *sources: Path) -> None:
        subprocess.run([java / "javac", "-nowarn", "-Xlint:-unchecked", "-d", out, "-cp", path, *sources], check=True)

    javac(tool, game, handover / "Agent.java", handover / "Probe.java", handover / "Timeline.java")
    subprocess.run([java / "java", "-cp", f"{tool}{os.pathsep}{game}", "Agent", opened], check=True)
    javac(classes, game, *proofs())
    javac(classes, os.pathsep.join(map(str, (classes, opened, game))), *(set(handover.glob("*.java")) - set(proofs())), *HERE.glob("*.java"))
    manifest = work / "region-manifest"
    for agent, file in (("Agent", jar), ("RegionAgent", second(jar))):
        manifest.write_text(f"Premain-Class: {agent}\n")
        subprocess.run([java / "jar", "cfm", file, manifest, "-C", classes, "."], check=True)
    return f"{classes}{os.pathsep}{game}", jar


def second(jar: Path) -> Path:
    """The handover brings its own agent. This one belongs to the demonstration."""
    return jar.with_name("own-" + jar.name)


def command(path: str, jar: Path, library: Path, program: str, arguments: list[str], cpus: str | None = None) -> list:
    pin = ["taskset", "-c", cpus] if cpus else []
    return [*pin, Path(os.environ["JAVA_HOME"]) / "bin/java", f"-javaagent:{jar}", f"-javaagent:{second(jar)}{'=seeded' if program in ('Repeat', 'RegionSpeed') else ''}", "--enable-native-access=ALL-UNNAMED",
            "--sun-misc-unsafe-memory-access=allow", "--add-opens", "java.base/java.lang=ALL-UNNAMED", "-Xmx8g", *answers(), "-cp", path, program, library, *arguments]


def option(arguments: list[str], name: str) -> str | None:
    if name not in arguments:
        return None
    i = arguments.index(name)
    value = arguments[i + 1]
    del arguments[i:i + 2]
    return value


def main() -> None:
    arguments = sys.argv[1:]
    cpus, library = option(arguments, "--cpus"), option(arguments, "--library")
    if len(arguments) < 2 or "JAVA_HOME" not in os.environ:
        sys.exit(__doc__)
    with tempfile.TemporaryDirectory(prefix="vessel-region-") as scratch:
        work = Path(scratch)
        path, jar = compile_region(class_path(Path(arguments[0]).resolve()), work)
        engine = Path(library).resolve() if library else build(TERRAIN, work / "terrain.so")
        folder = work / "server"
        folder.mkdir()
        sys.exit(subprocess.run(command(path, jar, engine, arguments[1], arguments[2:], cpus), cwd=folder).returncode)


if __name__ == "__main__":
    main()
