# Third-Party Notices: `marrow/mods/badopt`

This package is an **unofficial, clean-room Marrow port** inspired by
**BadOptimizations** by Thosea (`https://github.com/imthosea/BadOptimizations`).
It is not endorsed by or affiliated with Thosea.

## Upstream Pinned Reference

- Repository: `imthosea/BadOptimizations` (canonical GitHub slug for author Thosea)
- Pinned release tag: `v2.2.3` (`2025-06-20`)
- Pinned commit SHA: `e8b4b2b75b9617e6d162e5ad6e35f66f87b252ba`
- Verified SPDX license identifier: `MIT`
- Copyright notice: `Copyright (c) 2025 Thosea`
- Upstream license file: `LICENSE` (`1,072` bytes, git blob SHA
  `8cc0e77034768a03f85e622519b7576f7534824c`)

Note on upstream repository slug and later license change: `Thosea/BadOptimizations`
does not exist on GitHub; the canonical repository is `imthosea/BadOptimizations`.
Upstream later relicensed `v3.0.0+` (`main` `06404f2d6680e8e606ac54aaa2a69e6040fc2303`)
to `ISC`. This port is strictly pinned to the final MIT-licensed release `v2.2.3`
(`e8b4b2b75b9617e6d162e5ad6e35f66f87b252ba`).

## Provenance and Exclusions

- **Zero upstream Java source copied:** All `.blood` files in this package are
  original clean-room implementations authored from scratch for Marrow.
- **Zero upstream binary assets copied:** No upstream icons, screenshots, Gradle
  wrappers, or loader manifests (`fabric.mod.json`, `mods.toml`, Mixin configs,
  access wideners) are bundled.
- **Configuration compatibility:** Upstream config `v3` removed
  `enable_fps_string_caching`. Marrow retains `enable_fps_string_caching` and
  `enable_remove_redundant_block_entity_checks` as clean-room toggles alongside
  all upstream `v2.2.3` keys (defaulting both to `true` when reading upstream
  `badoptimizations.txt` files).

## Upstream Credits

Credit and thanks to **Thosea** (`imthosea`) for creating and maintaining
BadOptimizations.

## Upstream MIT License (`LICENSE`, `v2.2.3`)

```text
The MIT License (MIT)

Copyright (c) 2025 Thosea

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
```
