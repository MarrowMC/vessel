#!/usr/bin/env python3
"""Breaks light, features, trees and structures on purpose and checks that the proofs notice every break.

    JAVA_HOME=<JDK 25> python3 terrain/life/breaks.py LAUNCHER [light | features | trees | nether | end | centre | structures] [WORDS]

LAUNCHER as in `terrain/prove.py`. WORDS runs only the breaks that have them in their description or file.
Works on copies of the sources, three at a time.
"""
import os
import subprocess
import sys
import tempfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
from prove import build, compile_java, copy_sources, java, watcher  # noqa: E402

# What is wrong afterwards, the file, the line that is changed, and what it becomes.
LIGHT = [
    ("light does not fall through holes below islands", "light", "for c in 0..l.chutes.len()", "for c in 0..0u64"),
    ("two outlines that close only together stay open", "light", "t.closed[mine * t.outlines + other] == 0", "t.closed[mine * t.outlines] == 0"),
    ("sections above blocks are not stored", "light", "(near | (near << 1) | (near >> 1))", "(near | (near >> 1))"),
    ("light does not enter from the south", "light", "if south is .Some(n) { l.slots[n].front[b][ROW + x] }", "if south is .Some(n) { 0 }"),
    ("the sky shines through closed faces", "light", "if side == UP { l.raise(x, z, nh) }", ""),
    ("light does not come down into the next cell", "light", "<< 31 } } }", "& 0 } } }"),
    ("water and leaves let the sky straight through", "light", "if stop == 0 { (v >= dim)", "if stop == 0 { (v >= solid)"),
    ("a lamp darkens a brighter block", "light", "let new = blocks & ~lit", "let new = blocks"),
]
# Whole ground, where a biome or the weather decides: chunks beside a border of biomes, cold ones, and hills
# that are cold only at the top.
BORDER = ["-Dstructures=false", "DimensionProof", "LIBRARY", "8", "11", "overworld", "real", "704", "688"]
COLD = ["-Dstructures=false", "DimensionProof", "LIBRARY", "8", "11", "overworld", "real", "696", "572"]
HIGH = ["-Dstructures=false", "DimensionProof", "LIBRARY", "8", "-4172144997902289642", "overworld", "real", "368", "-1404"]
# Only the Nether has scattered ores.
# The surface step alone, on chunks with the biomes of the whole game.
GROUND = ["Proof", "LIBRARY", "surface", "8"]
DEBRIS = ["FeatureProof", "LIBRARY", "16", "11", "the_nether", ".*debris.*"]
# Here a break also tells what notices it: placed features in made-up ground, a part of FeatureProof, or a command.
FEATURES = [
    ("ores do not see air to the south", "world", "        || w.block(w.first(x, z - 1) + up) < w.airs || w.block(w.first(x, z + 1) + up) < w.airs", "        || w.block(w.first(x, z - 1) + up) < w.airs", "ore_.*"),
    ("the land under a blob is looked at in one chunk only", "world", "for cx in (x >> 4)..((end_x - 1) >> 4) + 1 {", "for cx in (x >> 4)..(x >> 4) + 1 {", "ore_granite_upper"),
    ("height maps do not rise", "world", "if y >= top { w.set_top(", "if y > top { w.set_top(", "trees_plains|kelp.*|lush.*"),
    ("no block is looked at later", "world", "if (kind & (LATER | LATER_ABOVE)) != 0", "if false", ".*mushroom.*|underwater_magma"),
    ("a chunk that is given back keeps its blocks", "world", "    for r in 0..w.past.runs.len() - m.runs {", "    for r in 0..0u64 {", "trees_.*"),
    ("the last column of an ore is left out", "ore", "for gz in from[q]..to[q] + 1 {", "for gz in from[q]..to[q] {", "ore_.*"),
    ("a ball is dropped if another one nearly covers it", "ore", "let safe: f64 = 0.000000001", "let safe: f64 = -0.5", "ore_.*"),
    ("gaps in a blob are filled", "ore", "mut from, mut to) { return torn_blob(", "mut from, mut to) && false { return torn_blob(", "ore_.*"),
    ("blobs with a gap have one block more", "ore", "for h in lo..hi + 1 {", "for h in lo..hi + 2 {", "ore_.*"),
    ("an ore's targets start one block higher", "ore", "if y < s.from ||", "if y <= s.from ||", "ore_.*"),
    ("sixteen blocks at once are one too many", "ore", "splat(many.to_u16())", "splat(many.to_u16() + 1)", "ore_dirt"),
    ("scattered ores round down", "ore", "* far).to_f64() + 0.5)", "* far).to_f64())", DEBRIS),
    ("the middle heights are not likelier", "amount", "lo + first + d.between(0, start)", "lo + first + d.between(0, start) * 0", "ore_.*"),
    ("a weight counts one more", "amount", "while hit >= ends[i]", "while hit > ends[i]", "cave_vines|lush.*"),
    ("the last bit of a sine is another one", "angle", "    if whole { return x + v", "    if false && whole { return x + v", "angles"),
    ("the last bit of a power is another one", "curve", "- (w + z * w)", "- w", "angles"),
    ("the last bit of a logarithm is another one", "curve", "f * f * (0.5 - 0.33333333333333333 * f)", "f * f * 0.5", "angles"),
    ("a table grows one entry too late", "java_set", "if i + 1 > size / 4 * 3 {", "if i > size / 4 * 3 {", "sets"),
    ("a bucket becomes a tree one entry too late", "java_set", "const CROWD: u8 = 8", "const CROWD: u8 = 9", "sets"),
    ("the root of a tree does not lead", "java_set", "        t.lead(b, root)\n        return true", "        return true", "sets"),
    ("small trees stay trees", "java_set", "const FEW: u64 = 6", "const FEW: u64 = 5", "sets"),
    ("questions that are joined ask for either", "check", "if every { old.and(has) }", "if every { old.or(has) }", "kelp.*|patch_melon.*"),
    ("a second normal number is thrown away", "dice", "d.spare = .Some(y * scale)", "d.spare = .None", "dripstone_cluster"),
    ("the biome of a position does not matter", "feature", "if !it.biomes.has(", "if false && !it.biomes.has(", BORDER),
    ("a feature gets the number of the one before", "feature", "terrain.dice.decoration_seed(p.seed, x, z), index, step", "terrain.dice.decoration_seed(p.seed, x, z), index + 1, step", "disk_sand"),
    ("a scan ends one block early", "feature", "    for _ in 0..steps {\n        if target", "    for _ in 1..steps {\n        if target", "cave_vines|lush.*|glow_lichen"),
    ("a choice takes the feature before", "feature", "return of[i].set_down(", "return of[0].set_down(", "trees_.*"),
    ("noise makes fewer plants", "feature", "/ factor) + offset) * ratio", "/ factor) - offset) * ratio", "kelp.*|bamboo.*"),
    ("nothing is told about chests", "feature_abi", "                if !b.world.is_current(i) { continue }\n", "                if !b.world.is_current(i) || b.world.extras[i] is .Chest { .. } { continue }\n", "monster_room.*"),
    ("the cold does not waver", "cold", "- (shift + y.to_f32()", "- (y.to_f32()", HIGH),
    ("snow does not whiten the grass", "frost", "if white != below {", "if false {", COLD),
    ("the crack of a geode starts no fluids", "geode", "if g.fluid.has(s) { w.ticks", "if false { w.ticks", "amethyst_geode"),
    ("crystals look the other way", "geode", "side + 6 } else { side }", "side + 6 } else { side ^ 1 }", "amethyst_geode"),
    ("a geode does not ask the noise near its edge", "geode", "+ 0.000000001\n", "* 0.0\n", "amethyst_geode"),
    ("icebergs end more steeply below the sea", "ice", "1.0 + d.unit32() / 2.0", "2.0 + d.unit32() / 2.0", "iceberg.*"),
    ("a crevasse goes on in a bend", "crevasse", "yaw + 3.1415927", "yaw + 3.0", "ice_crevasse"),
    ("a crevasse has no lid", "crevasse", "    if any { if it.lid", "    if false { if it.lid", "ice_crevasse"),
    ("branches of coral bend later", "coral", "upright >= 2 &&", "upright >= 3 &&", "warm_ocean_vegetation"),
    ("fingers at the side of a claw are shorter", "coral", "(if ahead { 2 } else { 3 }) + d.below(3)", "2 + d.below(3)", "warm_ocean_vegetation"),
    ("lichen never spreads from where it was put", "lichen", "if d.unit32() < it.chance {", "if d.unit32() < 0.0 {", "glow_lichen"),
    ("lichen may turn back", "lichen", "if s != BACK[way] { rest.push(s) }", "if s != way { rest.push(s) }", "glow_lichen"),
    ("ground that starts well is no ground", "patch", "return i != 0", "return false", "lush.*"),
    ("plants of a pool stay dry", "patch", "if wet != s {", "if false {", "lush.*"),
    ("pools leak", "patch", "if !p.walls[i].has(w.get(ax, ay, az)) { return false }", "if i != 4 && !p.walls[i].has(w.get(ax, ay, az)) { return false }", "lush.*"),
    ("the upper half of a plant is always dry", "plants", "let high = if it.water.has(w.get(x, y + 1, z)) { h[3] } else { h[2] }", "let high = h[2]", "deep_dripleaf"),
    ("columns lose their tip", "plants", "let l = if it.keep_tip { k } else { n - 1 - k }", "let l = n - 1 - k", "cave_vines"),
    ("discs look above every block", "plants", "if !joined { look_above(", "if true { look_above(", "disk_.*"),
    ("springs start in open caves", "plants", "if rocks != it.rocks || holes != it.holes", "if rocks != it.rocks", "spring_.*"),
    ("short bamboo has leaves", "plants", "if py - y >= 3 {", "if py - y >= 2 {", "bamboo.*"),
    ("vines try the west before the north", "plants", "const HOLDS: [u64; 5] = [1, 2, 3, 4, 5]", "const HOLDS: [u64; 5] = [1, 4, 3, 2, 5]", "vines"),
    ("magma lies open at its sides", "plants", "if !it.covers[BACK[side]].has(w.get(ax, ay, az)) { return false }", "", "underwater_magma"),
    ("two noises are asked at the same place", "provider", "slow.roughly_at(x + i * 54545,", "slow.roughly_at(x,", "flower_meadow"),
    ("pillars of the badlands end one block lower", "surface", "const PILLAR_FOOT: f64 = 64.0", "const PILLAR_FOOT: f64 = 63.0", GROUND),
    ("less water freezes in the frozen ocean", "surface", "r.unit64() > 0.15", "r.unit64() > 0.25", GROUND),
    ("a noise chooses the state before", "provider", "(1.0 + noise) / 2.0", "(0.8 + noise) / 2.0", "flower_.*"),
    ("the shore of a lake has its gaps elsewhere", "rooms", "if y >= y0 + LEVEL && d.below(2) == 0", "if y >= y0 + LEVEL && d.below(2) == 1", "lake_.*"),
    ("azaleas grow on slopes", "roots", "if w.is_air(below) || !w.is_air(above) { return false }", "if w.is_air(below) { return false }", "level_roots"),
    ("roots hang without a hold", "roots", "&& it.sturdy.has(w.get(px, py + 1, pz))", "", "level_roots"),
    ("sculk grows beside other growths", "sculk", "seen <= 2", "seen <= 3", "sculk_.*"),
    ("charges wander less far", "sculk", "> 144 { continue }", "> 100 { continue }", "sculk_.*"),
    ("veins stay on sculk", "sculk", "if it.block.has(w.get(ax, ay, az)) { left =", "if false { left =", "sculk_.*"),
    ("the wind blows the other way", "spikes", "let dx = terrain.ore.floor(v.x * down)", "let dx = terrain.ore.floor(-v.x * down)", "large_dripstone"),
    ("spikes harden only one block", "spikes", "if d.unit32() > it.far {", "if d.unit32() > 0.0 {", "pointed_dripstone"),
    ("what is not good enough at one place does not count", "asked", "if everything && ways.len() == 1 {", "if ways.len() == 1 {", "plants"),
    ("blocks that stand beside the middle hold like others", "asked", "doubt.add(s); good.add(s)", "good.add(s)", "plants"),
]
NETHER = [
    ("blobs are round by their own radius only", "nether_blob", "most - px.abs()", "ry - px.abs()"),
    ("deltas have a rim less often", "nether_delta", "d.unit64() < 0.9", "d.unit64() < 0.8"),
    ("half of a delta is missing", "nether_delta", "for turn in 0..2", "for turn in 0..1"),
    ("deltas replace the bricks of fortresses", "nether_delta", "&& !p.kept.has(w.get(x, l.y, z))", ""),
    ("basalt columns get lower too fast", "nether_columns", "high - far / 2 + 1", "high - far + 1"),
    ("a draw that decides nothing is left out", "nether_columns", "let _ = d.below(1)", ""),
    ("basalt columns fill lava at any height", "nether_here", "if hi < 2147483647 { from.push(hi + 1) }", ""),
    ("bedrock is a floor", "nether_layers", "some(least(out, outside(v, l.bedrock)))", "some(out)"),
    ("no floor lies at height 64", "nether_layers", "below = shut >> 63", "below = 0"),
    ("huge fungi have more stem in the corners", "nether_fungus", "!corner || d.unit32() < 0.1", "!corner || d.unit32() < 0.2"),
    ("glowstone grows where it touches two blocks", "nether_spread", "n == 1", "n >= 1"),
    ("the foot of a pillar is a full square", "nether_pillar", "px.abs() * pz.abs()", "0"),
    ("basalt pillars never break off", "nether_pillar", "!(d.unit32() < p.chance) || ", ""),
    ("fire needs its ground in its own place", "nether_scatter", "below = below.and(has)", "own = own.and(has)"),
]
END = [
    ("a chorus plant has no extra branch at the root", "end_chorus", "if forks == 0 { tries = tries + 1 }", ""),
    ("chorus branches look at the stem they come from", "end_chorus", "bz, side ^ 2)", "bz, side)"),
    ("chorus plants are not joined to end stone", "end_chorus", "= if c.roots.has(", "= if c.joins.has("),
    ("small islands are smaller", "end_ground", "(r + 1.0) * (r + 1.0)", "r * r"),
    ("gateways stand one block higher", "end_feature", "it.place(mut w, x, y, z)\n            w.extras", "it.place(mut w, x, y + 1, z)\n            w.extras"),
    ("a gateway that is gone still leads somewhere", "feature_abi", "if !b.world.is_current(i) { continue }", ""),
    ("gateways lead to a place near their block", "end_feature", "at: [x, y, z], exit, exact }", "at: [x, y, z], exit, exact: false }"),
]
CENTRE = [
    ("the platform is one block higher", "end_feature", ".Platform { it } => it.place(mut w, x, y, z)", ".Platform { it } => it.place(mut w, x, y + 1, z)"),
    ("what the host built lacks the upper end of every column", "end_ground", "for up in 0..r.many", "for up in 0..r.many - 1"),
    ("one spike is missing", "end_ground", "for i in 0..own.len()", "for i in 1..own.len()"),
    ("crystals look another way", "end_ground", "d.unit32() * 360.0f32", "d.unit32() * 180.0f32"),
]

TREES = [
    ("corners of leaves draw a number only if they need one", "tree_leaves", "(d.below(2) == 0 || all)", "(all || d.below(2) == 0)"),
    ("leaves hang without a leaf above", "tree_leaves", "if !g.has_leaf(", "if false && !g.has_leaf("),
    ("cherry branches that climb lie on their side", "tree_trunk", "if climbs { AS_IS } else { along(side) }", "along(side)"),
    ("a dark oak needs its room one block higher", "tree_feature", "y >= tall - s.upper_limit", "y > tall - s.upper_limit"),
    ("roots in mud stay clean", "tree_feature", "if r.mud.has(there) {", "if false && r.mud.has(there) {"),
    ("a fallen tree bridges a wider gap", "tree_feature", "if loose > 2 {", "if loose > 3 {"),
    ("the cap of a red mushroom shows other faces", "tree_feature", "let middle = r - 2", "let middle = r - 1"),
    ("sets are in another order than in Java", "java_set", "h ^ (h >> 16)", "h"),
    ("vines hold on to the wrong side", "tree_decor", "const HOLD: [u64; 4] = [1, 3, 2, 0]", "const HOLD: [u64; 4] = [3, 1, 2, 0]"),
    ("litter lies under overhangs", "tree_decor", "w.top(terrain.world.NO_LEAVES, x, z) - 1 - y", "w.top(terrain.world.NO_LEAVES, x, z) * 0 - 1000"),
    ("bees get each other's age", "tree_decor", "(2 + 10 * i)", "(2 + 10 * (bees - 1 - i))"),
    ("leaves live only five blocks from a log", "tree_rim", "const LAST: u64 = 6", "const LAST: u64 = 5"),
    ("leaves of other trees keep their distance", "tree_rim", "if was < far {", "if was < 7 {"),
    ("the surface is gone over along y first", "tree_rim", "    r.along_z(e, k, mut w, nx, nz)\n    r.along_y(e, k, mut w, nx, nz)", "    r.along_y(e, k, mut w, nx, nz)\n    r.along_z(e, k, mut w, nx, nz)"),
    ("blocks rest although what holds them may go", "asked", "if t == there || a.follow(n, t) != to { return .None }", ""),
    ("blocks answer to the neighbour on the other side", "asked", "let root = a.root(s, side)", "let root = a.root(s, side ^ 1)"),
    ("nobody hears of a fluid that must flow", "asked", "fluid: wishes & 3 == 1", "fluid: false"),
    ("pale moss climbs where it should not", "tree_moss", "if !w.loose.flip()", "if w.loose.flip()"),
]


def built(sets: str, each: int = 2, dimension: str = "overworld", *more: str, seed: int = 17) -> list:
    return ["Builds", "LIBRARY", str(each), str(seed), dimension, sets, *more]


# Made-up templates hold what the game's own hardly do: a piece's own water beside things that can take it up, and block
# entities on blocks that fall.
ODD = ["-Dodd=true", *built("shipwrecks|ocean_ruins", 20)]
STRUCTURES = [
    ("a piece's own water spreads into the piece", "structures/stamp", " && !k.full.contains(at.beside(d))", "", ODD),
    ("a block entity outlives its block", "structures/stamp", "HAS_ENTITY) { c.live = false } }", "HAS_ENTITY) { c.live = true } }", ODD),
    ("nobody minds that an update is due", "structures/joints", "w.strayed = true; return s", "", ["-Dodd=water,pointed_dripstone", *built("shipwrecks", 6)]),
    ("walls do not see what lies on them", "structures/joints", "j.presses[i + 1].has(above) { 2 }", "j.presses[i + 1].has(above) { 1 }", ["-Dodd=cobblestone_wall,oak_planks,water", *built("shipwrecks", 6)]),
    ("strongholds are only looked for where they were drawn", "structures/placement", "const RING_REACH: i32 = 8", "const RING_REACH: i32 = 0", ["Starts", "LIBRARY", "8", "60", "overworld"]),
    ("the game is asked for end cities without ground", "structures/start", "y >= 60 &&", "y >= -60 &&", ["Starts", "LIBRARY", "8", "60", "the_end"]),
    ("what the game lays out shapes the ground at a wrong height", "structures/start", '"ground_level_delta") ?? 0).to_i32()', '"ground_level_delta") ?? 0).to_i32() + 1', ["-Dvessel.ask=true", "Starts", "LIBRARY", "24", "2", "overworld"]),
    ("joints of what the game lays out are lost", "structures/start", '"source_ground_y", "source_z"]', '"source_ground", "source_z"]', ["-Dvessel.ask=true", "Starts", "LIBRARY", "24", "2", "overworld"]),
    ("spawners say nothing of other mobs", "structures/works", '    out.list("SpawnPotentials", terrain.structures.nbt.COMPOUND, 0)\n', "", built("mineshafts", 6)),
    ("water does not stay where a piece is put", "structures/stamp", "if s.fact(before, IS_WATER) { k.soak(s, mut w, l.at, state) }", "", built("shipwrecks|ocean_ruins")),
    ("spawners come once per chunk", "structures/build", "&& w.note_of(", "&& false && w.note_of(", built("mineshafts", 6)),
    ("rails are more often left out", "structures/dig", "0.7f32", "0.6f32", built("mineshafts", 4)),
    ("webs hang on one face", "structures/dig", "if held >= 2", "if held >= 1", built("mineshafts", 4)),
    ("pillars are shorter", "structures/dig", "down = far <= 20", "down = far <= 4", built("mineshafts", 6)),
    ("halves of doors do not follow each other", "structures/joints", "{ j.row[other.to_u64()].to_u16() } else { 0 }", "{ s } else { 0 }", built("shipwrecks", 6)),
    ("wrecks lie on the lowest ground", "structures/remains", "sum / (size.x * size.z)", "low", built("shipwrecks")),
    ("more of the third layer of a ruin stays", "structures/remains", "0.8, 0.7, 0.5]", "0.8, 0.7, 0.55]", built("ocean_ruins")),
    ("ruins never sink into holes", "structures/remains", "if top - 1 - low > 2 &&", "if false &&", built("ocean_ruins", 12)),
    ("fossils bring more ghasts", "structures/remains", "if !(r.unit32() < 0.5) { return }", "if !(r.unit32() < 0.7) { return }", built("nether_fossils", 30, "the_nether")),
    ("nothing is built after the game has helped", "structures/build", "what.to_i32() > after {", "what.to_i32() > after && after < 0 {", built("ocean_monuments", 12, seed=21)),
    ("the game's code sets blocks that the maps do not see", "guest_abi", "w.put(x, y, z, state.to_u16()); w.held(x, y, z)", "w.write(w.first(x, z) + (y - w.min_y).to_u64(), state.to_u16()); w.held(x, y, z)", built("desert_pyramids|igloos")),
    ("the slow noise of flowers is not rounded", "provider", "(x.to_f32() * scale).to_f64()", "x.to_f64() * f.scale", ["-Dfar=true", "FeatureProof", "LIBRARY", "40", "17", "overworld", "flower_meadow"]),
    ("features that are not known are left out", "feature", "    if !k.reached { k.spare = d.spare }\n    k.reached\n", "    false\n", built("desert_pyramids", 60, "overworld", "whole")),
]


def main() -> None:
    if len(sys.argv) not in (2, 3, 4) or "JAVA_HOME" not in os.environ:
        sys.exit(__doc__)
    wanted = sys.argv[2] if len(sys.argv) > 2 else ""
    words = sys.argv[3] if len(sys.argv) > 3 else ""
    with tempfile.TemporaryDirectory(prefix="vessel-breaks-") as scratch:
        classes = Path(scratch) / "classes"
        path = compile_java(Path(sys.argv[1]).resolve(), classes)
        watch = watcher(classes, Path(scratch) / "watch.jar")
        proofs = {
            "light": (LIGHT, ["LightProof", "LIBRARY", "cases"]),
            "features": (FEATURES, []),
            "trees": (TREES, ["TreeProof", "LIBRARY", "10", "21"]),
            "nether": (NETHER, ["DimensionProof", "LIBRARY", "12", "7", "the_nether", "made-up", "10", "10", "real", "-60", "40"]),
            "end": (END, ["FeatureProof", "LIBRARY", "12", "12", "the_end", "chorus.*|end_.*"]),
            "centre": (CENTRE, ["DimensionProof", "LIBRARY", "13", "7", "the_end", "real", "-6", "-6"]),
            "structures": (STRUCTURES, []),
        }

        def notices(name: str, what: str, file: str, old: str, new: str, proof: list | str) -> bool:
            folder = Path(scratch) / name
            copy = folder / "terrain"
            copy_sources(copy, "life", "proof", "demo")
            source = copy / "src" / f"{file}.blood"
            text = source.read_text()
            if text.count(old) != 1:
                print(f"MISSED   {what}: its line is there {text.count(old)} times", flush=True)
                return False
            source.write_text(text.replace(old, new))
            try:
                library = build(copy, folder / "broken.so")
            except subprocess.CalledProcessError:
                print(f"MISSED   {what}: it does not build", flush=True)
                return False
            command = proof if isinstance(proof, list) else ["FeatureProof", "LIBRARY", "16", "11", "overworld", proof]
            command = [library if word == "LIBRARY" else word for word in command]
            run = subprocess.run([*java(path), watch, "-Denough=true", *command], cwd=folder, capture_output=True, text=True)
            verdict = [line for line in run.stdout.splitlines() if " wrong" in line]
            # A proof that stops without a count has noticed something, too, but the reader should know.
            told = verdict[-1] if verdict else f"the proof stopped: {(run.stdout + run.stderr).strip()[-200:]}"
            # A proof that had nothing to compare fails as well, but it has seen nothing.
            seen = run.returncode != 0 and not told.startswith("BUILDS 0 chunks")
            print(f"{'noticed' if seen else 'MISSED '}  {what}: {told}", flush=True)
            return seen

        jobs = [(f"{group}{i}", *one, *([proof] if proof else [])) for group, (breaks, proof) in proofs.items() if wanted in ("", group)
                for i, one in enumerate(breaks) if words in one[0] or words == one[1]]
        with ThreadPoolExecutor(3) as pool:
            missed = [found for found in pool.map(lambda job: notices(*job), jobs) if not found]
    sys.exit(f"{len(missed)} of {len(jobs)} breaks were not noticed" if missed else 0)


if __name__ == "__main__":
    main()
