# Third-Party Notices: `marrow/mods/ferrite`

This package is an **unofficial, clean-room Marrow port** inspired by **FerriteCore**
(`malte0811/FerriteCore`). It is not endorsed by or affiliated with `malte0811`.

## Upstream Pinned Reference

- Repository: `https://github.com/malte0811/FerriteCore`
- Branch: `1.21.1`
- Commit SHA: `fa7e105e8f21578765c94d9a07e45ddbc606b0db` (`v7.0.3`, `2026-01-25`, Minecraft `1.21.1`)
- SPDX License Identifier: `MIT`
- Upstream license file: `LICENSE` (`1,065` bytes, git blob SHA `bde7fc3cdb90c343323b9a1405850d10d5e1d34b`)

## Inspected Upstream Design Files

Only the upstream `LICENSE` and Java source design were read as static text to
reproduce the memory-reduction algorithms in pure Blood:

- `Common/src/main/java/malte0811/ferritecore/fastmap/FastMap.java`
- `Common/src/main/java/malte0811/ferritecore/fastmap/FastMapKey.java`
- `Common/src/main/java/malte0811/ferritecore/fastmap/BinaryFastMapKey.java`
- `Common/src/main/java/malte0811/ferritecore/fastmap/CompactFastMapKey.java`
- `Common/src/main/java/malte0811/ferritecore/fastmap/PropertyIndexer.java`
- `Common/src/main/java/malte0811/ferritecore/fastmap/table/FastmapNeighborTable.java`
- `Common/src/main/java/malte0811/ferritecore/fastmap/table/CrashNeighborTable.java`
- `Common/src/main/java/malte0811/ferritecore/fastmap/table/NeighborTableBase.java`
- `Common/src/main/java/malte0811/ferritecore/ducks/FastMapStateHolder.java`
- `Common/src/main/java/malte0811/ferritecore/impl/StateHolderImpl.java`
- `Common/src/main/java/malte0811/ferritecore/impl/Deduplicator.java`
- `Common/src/main/java/malte0811/ferritecore/impl/BlockStateCacheImpl.java`
- `Common/src/main/java/malte0811/ferritecore/mixin/config/FerriteConfig.java`
- `Common/src/main/java/malte0811/ferritecore/mixin/mrl/ModelResourceLocationMixin.java`
- `Common/src/main/java/malte0811/ferritecore/hash/VoxelShapeHash.java`
- `Common/src/main/java/malte0811/ferritecore/hash/ArrayVoxelShapeHash.java`
- `Common/src/main/java/malte0811/ferritecore/hash/DiscreteVSHash.java`
- `Common/src/main/java/malte0811/ferritecore/hash/SliceShapeHash.java`
- `Common/src/test/java/malte0811/ferritecore/fastmap/FastMapTest.java`

Note: Upstream `1.21.1` (`v7.0.3`) provides `BinaryFastMapKey` (power-of-two bitmask)
and `CompactFastMapKey` (dense mixed-radix stride). This Marrow port implements both
and also exposes `KeyMode.Linear` as an explicit dense delta-stride variant.

## Provenance and Exclusions

- **Zero upstream Java source copied:** All `.blood` files in this package are
  original clean-room implementations authored for Marrow with zero Forge,
  NeoForge, Fabric, Quilt, Mixin, or ASM hooks.
- **Excluded upstream files (never bundled in Marrow):**
  - All `Common/src/**/*.java`, `Fabric/**`, and `NeoForge/**` source files
  - All `*.mixin.json`, `fabric.mod.json`, `neoforge.mods.toml`, and `pack.mcmeta` files
  - `Common/src/main/resources/logo.png` and Gradle build/wrapper files

## Upstream Credits

Credit and thanks to **malte0811** for creating and maintaining FerriteCore under
the MIT License.

## Upstream MIT License (`LICENSE`)

```text
MIT License

Copyright (c) 2020 malte0811

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```