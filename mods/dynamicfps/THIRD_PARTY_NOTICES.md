# Third-Party Notices: `marrow/mods/dynamicfps`

This package is an **unofficial, clean-room Marrow port** of **Dynamic FPS**
(`juliand665/Dynamic-FPS`). It is not endorsed by or affiliated with Julian
Dunskus or LostLuma.

## Upstream Pinned Reference

- Repository: `https://github.com/juliand665/Dynamic-FPS`
- Branch `main`: commit `fa09373b4112c324468f32177dbaeafb5f469278` (`v3.11.10`,
  `2026-10-20`)
- SPDX license identifier: `MIT`
- Copyright: `Copyright (c) 2019 - 2024 Julian Dunskus`
- Upstream license file: `LICENSE` (`1,078` bytes, git blob SHA
  `21a2ab59e2b6cf46c4ac7b6012b1d4e99ce2d555`)

## Provenance and Mapping Notes

- **Zero upstream Java source copied:** All `.blood` files in this package are
  original clean-room Blood implementations authored for Marrow with `caps: []`
  and zero third-party loader, Mixin, or native-download hooks.
- **State naming:** `PowerState.OnBattery` maps 1:1 to upstream
  `PowerState.UNPLUGGED`. The `bcfg` codec emits `states.on_battery` and accepts
  `states.unplugged` as an alias when decoding.
- **Config mapping:** `IdleConfig.abandoned_after_sec` maps 1:1 to upstream
  `idle.timeout` (default `300` seconds). `StateConfig.run_garbage_collector`
  maps 1:1 to upstream `Config.runGarbageCollector`, and `decode_config` also
  accepts legacy `run_gc_on_unfocus`, `idle_time`, `idle_time_sec`, and
  `volume_multiplier` keys.
- **Excluded upstream files:** All Java sources, Gradle build metadata, Fabric
  and NeoForge loader mixins, Cloth Config screens, localization JSONs, and
  runtime native battery-library downloaders are excluded.

## Upstream Credits

Credit and thanks to **Julian Dunskus** (`juliand665`), **LostLuma**, and the
Dynamic FPS contributors for creating and maintaining Dynamic FPS under the MIT
License.

## Upstream MIT License (`LICENSE`)

```text
MIT License

Copyright (c) 2019 - 2024 Julian Dunskus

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
