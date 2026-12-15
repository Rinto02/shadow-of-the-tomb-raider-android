# Dual DXVK: 1.9 for System, 3.2.1 for imported custom drivers (`dual-dxvk-v1`)

Branch `modern-dxvk`, a **branch test build, not a release**. The
released v1.1.0 on `main` is DXVK-Native 1.9.2b for every driver, and
nothing here changes that until a device test says it should. CI green
is not device proof: no 3.2.1 build of *this* game has ever loaded on
a phone.

## Why two backends, and what the evidence actually is

The evidence is from the sibling ROTTR PC port, not from SOTTR. There,
upstream DXVK 3.2.1 (pinned `83247ae03db742faee609d31619a86dcdbfe0a3e`)
renders on an imported Turnip 27 driver but shows a black scene on the
Qualcomm System driver of the same test phone (Adreno 825), after the
signed-zero float-controls and opaque-present-alpha fixes were both
device-tested and neither was sufficient. ROTTR therefore ships both
backends and picks one from the launcher's driver setting; this branch
adapts that arrangement to SOTTR.

That is a reason to test, not a result. SOTTR is a different binary
with different shaders: 3.2.1 may render, black-screen, crash, glitch
or simply be slower here, and Turnip rendering in ROTTR proves none
of it. **No FPS promise.** The v1.1.0 device sample is GPU-bound
(28 FPS, CPU 43%, GPU 97%, battery 39 °C at 540p/low/60, ZeroFG off),
so what modern DXVK can plausibly move is shader quality/compile,
descriptor and recording cost, dynamic rendering on a tile-based GPU
and present pacing — it cannot repeal the GPU budget, and heat is
unresolved either way.

One thing this branch is *not* for: issue #1's lighting glitches. The
reporter confirmed on v1.1.0 that the System driver glitches are gone
(the glitchy route was an imported Turnip). System users already have
a clean picture on 1.9; nobody should be sent to a custom driver to
fix that report.

## Selection

Two complete game libraries ship in the APK (so the APK grows):

| Launcher driver | Library | Backend |
| --- | --- | --- |
| System / Auto / bundled Turnip | `libmain19.so` | DXVK-Native 1.9.2b, as released |
| Imported custom driver (`.zip`/`.so`) | `libmain.so` | DXVK 3.2.1 |

`SottrActivity.useModernDxvk()` decides once, caches it, and
`getLibraries()` loads exactly one of them before any native code
runs; the game process is killed in `onDestroy`, so a changed driver
takes effect on the next start. The launcher intent wins and says
exactly `custom` only when `VulkanDriverManager.findSelected()`
resolved a real import; without an intent extra the saved selection
is resolved the same way. A stale `custom:<deleted>` pref is
normalised to Auto and can never select 3.2.1. Note the rule is
*imported*, not *Turnip*: any imported driver, Turnip or not, gets
3.2.1. Bundled Turnip stays on 1.9 (on the test phone's Adreno 825 it
falls back to the System driver anyway).

Every launch logs `[driver] dual-dxvk-v1 backend=dxvk-3.2.1` or
`backend=dxvk-native-1.9`, and the diagnostic header carries the
`dual-dxvk-v1` marker plus the backend the *current* launcher
selection would load. If the driver was changed after playing, the
launch's own backend line is the truth for that launch.

**Probe-fallback limit.** Selection is known in Java; the driver that
actually loads is known only natively, after the library is chosen.
If an imported driver fails its native probe and falls back to the
System driver, 3.2.1 is already loaded — exactly the combination
that was black in ROTTR. A black scene with a custom driver selected
must therefore be read against the log's loaded-driver lines before
blaming 3.2.1-on-Turnip, and the way out is selecting System
explicitly, not reinstalling.

## Caches

Modern only, and separate: 3.2.1 has no `DXVK_STATE_CACHE_PATH`, so
Java points `DXVK_SHADER_CACHE_PATH` at
`user/dxvk_cache/custom-<import-id>/dxvk321/` (the import directory
name, sanitised — re-importing a driver gets a fresh cache). That
tree is already counted and wiped by Clear Cache. **The first modern
launch therefore recompiles shaders/pipelines**: expect a slower
first load and compile stutter, and judge smoothness on a second
launch, not the first.

The 1.9 side is untouched on purpose. Its state/pipeline caches and
the Mesa cache keep the exact released locations — ROTTR's
`driver-cache-v1` re-namespacing of 1.9/Mesa caches is deliberately
*not* imported here, so trying this branch and going back to System
(or back to v1.1.0) finds the old caches where they were. No
texture/cache fix is claimed; cold-cache slow textures remain a
first-time-only cost.

## Switches and logging on the modern backend

- **Async / cache perf switches are only partial on 3.2.1.** They are
  1.9-era levers: `DXVK_ASYNC`, `DXVK_STATE_CACHE` and
  `dxvk.enableStateCache` do not exist in the 3.2.1 source, and
  3.2.1 creates no `VkPipelineCache` — its own compiler workers and
  shader cache replace them. Do not read those two switches as
  toggling the same thing on both backends, and do not A/B-claim them
  on the modern backend.
- **Info-level DXVK logging is temporary.** The modern backend runs
  DXVK's log at `info` for this branch test because device
  compatibility (`Found device:` / `Skipping: <reason>`) is
  `Logger::info` in 3.2.1 and must be visible in the exported log.
  The 1.9 backend keeps the released errors-only logging. Info
  logging comes back down before any release; it is test
  instrumentation, not a feature.
- **ZeroFG is wired into both backends but unproven on modern.** The
  presenter hook exists in the 1.9 library (device-verified at x2 in
  v1.0.2) and in the 3.2.1 library, where no device has ever run it.
  Generated-frame counters in the log are the proof, not a smoother
  feel or a higher HUD number alone.

Graphics settings, resolution, AOT, saves, touch and rumble are the
same code in both libraries; the only intended difference is the
D3D11→Vulkan layer and its cache.

## Device test sequence

Same scene and same settings for every step (note them; saved
settings silently override defaults). Return the exported log plus a
HUD screenshot — FPS, CPU, GPU, battery temperature — for each step.

1. **System Vulkan, ZeroFG off** — the 1.9 control. Confirm
   `dual-dxvk-v1 backend=dxvk-native-1.9` and that the game looks and
   runs like v1.1.0. If this step regresses, the dual packaging
   itself is broken and the later steps prove nothing.
2. **Imported Turnip, ZeroFG off** — confirm
   `backend=dxvk-3.2.1` and that the log shows the imported driver
   actually loaded (not a probe fallback to System). First launch
   compiles the new shader cache; launch a second time and measure
   that one in the same scene as step 1. Black, glitched, crashed or
   slower are all possible and all worth the log.
3. **Only if step 2 renders: imported Turnip, ZeroFG x2** — proof is
   the generated-frame counter in the log, then the same-scene HUD
   numbers against step 2.

What settles it: same-scene FPS/GPU/temperature on the second modern
launch versus the System control, with the backend and loaded-driver
lines in the log. Until that exists, this branch has no performance
or visual claim of any kind.
