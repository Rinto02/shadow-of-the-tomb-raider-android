# Dual DXVK: 1.9 for System, 3.2.1 for compatible imported drivers (`dual-dxvk-v2`)

Branch `modern-dxvk`, a **branch test build, not a release**. The
released v1.1.0 on `main` is DXVK-Native 1.9.2b for every driver, and
nothing here changes that until device tests say it should. CI green
is not device proof, and `dual-dxvk-v2` itself has never run on a
phone yet: the device evidence below is the earlier `dual-dxvk-v1`
CI #119 build that v2 answers.

## Why two backends, and what the evidence actually is

The original evidence was from the sibling ROTTR PC port. There,
upstream DXVK 3.2.1 (pinned `83247ae03db742faee609d31619a86dcdbfe0a3e`)
renders on an imported Turnip 27 driver but shows a black scene on the
Qualcomm System driver of the same test phone (Adreno 825), after the
signed-zero float-controls and opaque-present-alpha fixes were both
device-tested and neither was sufficient. ROTTR therefore ships both
backends and picks one from the launcher's driver setting; this branch
adapts that arrangement to SOTTR.

**CI #119 (`dual-dxvk-v1`, `943a2d4`) on the SOTTR test phone:**

- **System driver worked** on DXVK-Native 1.9, ZeroFG x2 included.
- **Imported n-plus-turnip-V11 (Mesa 26.3.2) crashed on modern**,
  twice. Selection alone gave it 3.2.1; DXVK skipped the only device
  because `VK_KHR_load_store_op_none` was missing, there were no
  adapters, and factory creation crashed on the null factory.
- **Another, supported driver worked on modern DXVK, but with a
  glitch.** Which driver, what FPS and the log are still pending, so
  the glitch has no diagnosed cause and v2 does not claim to fix it —
  v2 changes which drivers reach 3.2.1, not how 3.2.1 renders for a
  driver that already passed.

That is still a reason to test, not a result. **No FPS promise.** The
v1.1.0 device sample is GPU-bound (28 FPS, CPU 43%, GPU 97%, battery
39 °C at 540p/low/60, ZeroFG off), so what modern DXVK can plausibly
move is shader quality/compile, descriptor and recording cost,
dynamic rendering on a tile-based GPU and present pacing — it cannot
repeal the GPU budget, and heat is unresolved either way.

One thing this branch is *not* for: issue #1's lighting glitches. The
reporter confirmed on v1.1.0 that the System driver glitches are gone
(the glitchy route was an imported Turnip). System users already have
a clean picture on 1.9; nobody should be sent to a custom driver to
fix that report.

## Selection and the launch preflight (`dual-dxvk-v2`)

Two complete game libraries plus a small probe ship in the APK (so the
APK grows):

| Launcher driver | Library | Backend |
| --- | --- | --- |
| System / Auto / bundled Turnip | `libmain19.so` | DXVK-Native 1.9.2b, as released |
| Imported custom driver, preflight pass | `libmain.so` | DXVK 3.2.1 |
| Imported custom driver, preflight fallback | `libmain19.so` | DXVK-Native 1.9.2b, **same imported driver** |

Selection alone is what crashed CI #119, so an imported driver is now
checked before any game library loads. `SottrActivity.useModernDxvk()`
resolves the custom candidate once (the launcher intent wins and says
exactly `custom`, with dir/lib, only when
`VulkanDriverManager.findSelected()` resolved a real import; without
an intent extra the saved selection is resolved the same way; a stale
`custom:<deleted>` pref is normalised to Auto and can never select
3.2.1), and that same resolved candidate is what the native env names
later, so the driver that was checked is exactly the driver that
loads. With no candidate nothing is probed. With one,
`libvkpreflight.so` opens that driver and checks it against the full
DXVK 3.2.1 requirements — not just the one extension CI #119 happened
to hit. Pass loads 3.2.1; fallback loads 1.9 with the imported driver
kept; any preflight error at all (probe library missing, JNI failure,
malformed answer) is a loud fallback to 1.9, never 3.2.1 on an
unchecked driver. The decision is cached, and the game process is
killed in `onDestroy`, so a changed driver takes effect on the next
start. Note the rule is still *imported*, not *Turnip*: any imported
driver, Turnip or not, is preflighted. Bundled Turnip stays on 1.9
(on the test phone's Adreno 825 it falls back to the System driver
anyway).

**EXT alias (`dxvk-modern-v6`).** DXVK 3.2.1 upstream asks for
`VK_KHR_load_store_op_none`; the branch patches DXVK to also accept
the `VK_EXT_load_store_op_none` alias, and logs
`dxvk-modern-v6 load-store-op-none choice=...`. The preflight counts
either one and says which it saw (`load-store=khr|ext|none`), so a
driver missing only the KHR name is not rejected for the name — and a
driver with neither, or missing anything else 3.2.1 needs, falls back
instead of crashing. Whether n-plus-turnip-V11 has the EXT alias is
exactly what its v2 preflight line will say; do not predict it.

**One driver open per process.** The probe keeps the imported driver
it opened; `vk_driver.cpp` borrows its `vkGetInstanceProcAddr`
(`sottr_vk_preflight_gipa`, never `dlclose`d) and runs the existing
adapter probe on it, logging `driver-open=preflight-reused`. A custom
launch also skips the System Vulkan GPU query entirely (kgsl name
only), so no second driver is touched in between. If no borrowed
entry exists, the old adrenotools path runs and says so
(`driver-open=adrenotools`). As a last line, factory creation guards
a failed or empty `CreateDXGIFactory1` with a loud `E_FAIL` — the
CI #119 null crash cannot recur even if something upstream of it is
wrong.

Every launch logs one line, in logcat, `runtime.log` and
`last_diag.txt`: `dual-dxvk-v2 preflight=pass|fallback backend=...
load-store=khr|ext|none ...`, or
`preflight=skipped backend=dxvk-native-1.9 reason=not-imported-driver`
for System/Auto/bundled. It is also written to
`user/last_dxvk_preflight.txt` with the driver dir/lib, and the
diagnostic header shows it as `DXVK Preflight (last launch):`,
labelled stale when it was recorded for a different driver than the
current selection. The header's selected line no longer claims 3.2.1
for a custom driver: the backend is decided by the launch preflight.

**Residual probe-fallback limit.** The preflight runs before the
library choice, which removes the CI #119 case. If a driver that
passed somehow fails the native adapter probe afterwards, 3.2.1 is
already loaded and `vk_driver.cpp` falls back to the System driver,
loudly — the combination that was black in ROTTR. A black scene with
a custom driver selected must therefore be read against the preflight
and loaded-driver lines before blaming 3.2.1-on-Turnip, and the way
out is selecting System explicitly, not reinstalling.

## Caches

Modern only, separate, and only when the final backend is modern: a
preflight fallback sets no modern cache env at all. 3.2.1 has no
`DXVK_STATE_CACHE_PATH`, so Java points `DXVK_SHADER_CACHE_PATH` at
`user/dxvk_cache/custom-<import-id>/dxvk321/` (the import directory
name, sanitised — re-importing a driver gets a fresh cache). That
tree is already counted and wiped by Clear Cache. **The first modern
launch therefore recompiles shaders/pipelines**: expect a slower
first load and compile stutter, and judge smoothness on a second
launch, not the first.

The 1.9 side is untouched on purpose, fallback launches included.
Its state/pipeline caches and the Mesa cache keep the exact released
locations — ROTTR's `driver-cache-v1` re-namespacing of 1.9/Mesa
caches is deliberately *not* imported here, so trying this branch and
going back to System (or back to v1.1.0) finds the old caches where
they were. No texture/cache fix is claimed; cold-cache slow textures
remain a first-time-only cost.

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
  v1.0.2, and System x2 worked again in CI #119) and in the 3.2.1
  library, where no returned log has shown it generating yet.
  Generated-frame counters in the log are the proof, not a smoother
  feel or a higher HUD number alone.

Graphics settings, resolution, AOT, saves, touch and rumble are the
same code in both libraries; the only intended differences are the
D3D11→Vulkan layer, its cache, and which driver the preflight allows
onto it.

## Device test sequence

Same scene and same settings for every step (note them; saved
settings silently override defaults). Return the exported log plus a
HUD screenshot — FPS, CPU, GPU, battery temperature — for each step.

1. **System Vulkan, ZeroFG off** — the 1.9 control. Confirm
   `dual-dxvk-v2 preflight=skipped backend=dxvk-native-1.9` and that
   the game looks and runs like v1.1.0 / CI #119 System. If this step
   regresses, the dual packaging itself is broken and the later steps
   prove nothing.
2. **Imported n-plus-turnip-V11 (Mesa 26.3.2), ZeroFG off** — the
   CI #119 crash driver. Either outcome is a pass for v2, and the log
   line says which: `preflight=pass ... load-store=ext` (it had the
   EXT alias; modern must then actually render, with the
   `dxvk-modern-v6 load-store-op-none choice=` line in the DXVK log),
   or `preflight=fallback` naming what is missing, with the game
   running on 1.9 and the log proving the *imported* driver loaded
   (`driver-open=preflight-reused`, custom-driver summary), not a
   silent System switch. The CI #119 null-factory crash in either
   case means v2 failed.
3. **The other supported driver from CI #119, ZeroFG off** — name the
   driver this time. Confirm `preflight=pass` and the imported driver
   actually loaded. First modern launch compiles the new shader
   cache; launch a second time and measure that one in the same scene
   as step 1. The CI #119 glitch is **not** claimed fixed: screenshot
   it in a known scene with the log, so it can be diagnosed instead of
   guessed at.
4. **Only if a modern step renders: that driver, ZeroFG x2** — proof
   is the generated-frame counter in the log, then the same-scene HUD
   numbers against the ZeroFG-off modern step.

What settles it: the preflight line plus loaded-driver lines for
every launch, no CI #119 crash on n-plus-turnip-V11, and same-scene
FPS/GPU/temperature on the second modern launch versus the System
control. Until that exists, this branch has no performance or visual
claim of any kind.
