# Changelog

All entries below are for **Shadow of the Tomb Raider** on Android. (This project was forked from an earlier MIT-licensed Android recompilation runtime; that project's changelog and benchmarks described a different game, did not apply here, and have been removed.)

## Unreleased — ZeroFG device-creation crash fix (2026-12-13)

- **Crash fix from device log `sottr-log-20261213-083419`:** game crashed inside `D3D11CreateDevice` (host pc=0, no `SOTTRZeroFG` ready/generated lines) on the custom DD-Turnip v1.4.2 driver at 540p/Balanced/30. Root cause candidate in the Vulkan 1.3 fix below: it appended `VkPhysicalDeviceVulkan12/13Features` core structs to DXVK's `VkDeviceCreateInfo` chain, but DXVK 1.9 enables the same functionality through the extension structs (timeline semaphore, synchronization2 KHR, float16/int8) and the Vulkan spec forbids core + extension equivalents in one chain — a driver may crash instead of returning an error, so fail-open retry never ran. The presenter now enables synchronization2 in DXVK's existing struct (core or KHR form) or appends `VkPhysicalDeviceSynchronization2FeaturesKHR` + `VK_KHR_synchronization2` extension when advertised, enables shaderFloat16 only in a struct DXVK already carries, sets `shaderStorageImageExtendedFormats` in the Features2 struct when DXVK uses one (previously claimed enabled but never set), guards every interposed Vulkan entry point against a NULL proc-addr (returning an error instead of calling through NULL), tracks the live VkInstance instead of caching the first (stale instance → NULL lookups), and logs `SOTTRZeroFG` lines to stderr as well as logcat so they survive in the exported diagnostic log (logcat tail was evicted by MIUI input spam). Diagnostic header now includes `zerofg=<0|2|3|4>`. Not device-verified yet: retest ZeroFG x2 + 540p + render scale 75% + 30 FPS cap, expect `[SOTTRZeroFG] device captured api 1.3 sync2 1`, `ZeroFG ready`, generated count in stderr.log; HUD FPS counts real frames only.

## Unreleased — ZeroFG frame generation (2026-12-12)

- **ZeroFG Frame Generation switch** in Graphics & Controls: Off (default) / x2 / x3 / x4, cycling. ZeroFG (hy300leosquizz-ctrl, Apache-2.0, fetched pinned `2d15f6e` at build time) records interpolation work into our command buffer; the presenter hook (`gfx/dxvk/zerofg_presenter.cpp`, interposed on DXVK's Vulkan loader entry) copies each real frame to a 2-slot history, acquires extra swapchain images, generates the in-between frames (ReallyZero economy engine), presents them first under FIFO with pacing, then the real frame. Off is a pure pass-through; any failure fails open to normal presentation and disables frame generation for the session. Experimental: adds GPU work/heat and one frame of latency; best with the 30 FPS cap. Not device-verified yet.
- **ZeroFG Vulkan 1.3 fix (2026-12-13):** DXVK-Native 1.9.2b requests a Vulkan 1.1 instance, so ZeroFG's Create (needs effective >= 1.3 + synchronization2) would always fail and frame generation would silently never run. When ZeroFG is on, the presenter now bumps the instance apiVersion to 1.3 (fail-open to DXVK's original create info), appends the Vulkan 1.2 shaderFloat16 + 1.3 synchronization2 feature structs when supported and missing from DXVK's chain, reports effective version as min(instance, device), rotates 8 frame contexts (never reuse one still in flight), and raises the pacing-sleep cap 8 ms → 25 ms so generated frames sit at the midpoint instead of bunching (8/32 ms judder at 25 FPS). HUD FPS still counts real frames only; judge by smoothness + `SOTTRZeroFG` log (`device captured api 1.3 sync2 1`, `ZeroFG ready`, generated count). Not device-verified yet.

## Unreleased — Graphics compression switches (2026-12-12)

- **12 individual graphics-compression switches** in Graphics & Controls, each forcing one real game registry value (`HKCU\Software\Eidos Montreal\Shadow of the Tomb Raider\Graphics`, names verified against a PC registry dump) at launch — ON = cheap value, OFF = normal value: Resolution Scale 100/75/50% (`ResolutionModifier` 1000/750/500, default 100%), Texture Quality Low, Shadow Quality Low, Contact Shadows Off, Ambient Occlusion Off, Anti-Aliasing SMAA (no MSAA; DXVK `disableMsaa` already on), Anisotropic Trilinear, FidelityFX CAS Sharpening, Volumetric Lighting Off, Tessellation Off, Screen Reflections Off, Level of Detail Low. All default on except scale. No frame-generation/FSR-upscaling switch: not supported in this DX11 build (DLSS/XeSS are DX12-only); CAS is the supported sharpening companion to resolution scale. Not device-verified yet.

## Unreleased — Split performance switches (2026-12-12)

- **Performance Tweaks split into 5 individual on/off switches** in Graphics & Controls (each its own env, so heat/stutter can be A/B tested singly): Async Shader Compile (`W64_PERF_ASYNC` → `DXVK_ASYNC`, compiler threads 2), Big-Core CPU Affinity (`W64_PERF_AFFINITY`), Low Frame Latency (`W64_PERF_LATENCY` → `dxgi.maxFrameLatency=1` at 30 FPS, else 2), Shader / Pipeline Cache (`W64_PERF_CACHE` → DXVK state cache + Mesa 512 MB + pipeline-cache save every 900 presents), Light Balanced Profile (`W64_PERF_LIGHT`, toggling reseeds the game config). All default on; unset switches inherit the previous master toggle. Off is explicit (`DXVK_ASYNC=0` etc.), not just unset.

## Unreleased — Performance tweaks batch (2026-12-12)

- Merged `release/v1.0.1` (loggers off) into `main`.
- **Performance Tweaks toggle** in Graphics & Controls (default on): DXVK async pipeline compilation + persistent state cache explicitly on, Mesa shader cache 512 MB, Vulkan pipeline cache saved every 900 presents (survives kills), DXVK compiler threads capped at 2 (heat), `dxgi.maxFrameLatency=1` at 30 FPS for tighter pacing.
- **CPU affinity:** game/guest threads pinned to big cores (cpu_capacity >= 60% of max; prime+gold on Snapdragon 8s Gen 4).
- **Lighter Balanced profile** under perf tweaks even on 12 GB (device proof: flagship Balanced at 720p pins GPU 100%, 16-26 FPS, 42 C): lower texture/sampler/mesh/shadow/AO, FSR upscaling.
- **Defaults:** 30 FPS stable pacing + 540p (was 60/720p); both still changeable in launcher. Existing saved settings are kept.

## v1.0.1 (2026-12-12)

- **All loggers disabled (errors only)** for FPS/heat: runtime `w64_log` drops verbose lines before formatting (opt back in with `W64_LOG=1`), watchdog thread dumps and input logging no longer default on, DXVK log level `none` (errors still surface), JIT info prints and Java/SDL verbose logs removed. Crash/fatal lines and backtraces are always kept.
- Eclipse launcher design (3 categories: Choose Game → "✓ Game Imported", Graphics & Controls, Exit), new eclipse/Lara launcher icon, bottom hint text removed.
- Full on-screen controller customization: drag anywhere, per-element resize (D-pad 4 bound as one group, joystick separate), opacity, reset; rectangle LB/LT/RB/RT (LB first); gamepad-connected name popup top-right; Tweaks gamepad management.
- SDL entry resolved by soname + uncompressed/page-aligned native libraries.
- All RE2/Resident Evil/Umbrella leftovers removed; SOTTR icon in README.
- Gameplay proof screenshots + test device (**Redmi Turbo 4 Pro · Snapdragon 8s Gen 4 · Adreno 825 · 12/256 GB · Android 17**) in all MD files: menu 22 FPS, cutscenes 24–26, gameplay 16–26 (GPU-bound; 540p/low recommended, stutter/heat at 720p known).

## v1.0 (2026-12-12)

- Package renamed `com.sottr.android` (namespace, applicationId, Java package, JNI symbols, data/media paths). Clean install required: Android treats it as a new app, so game data must be re-imported (or moved to `Android/data/com.sottr.android/` + `Android/media/com.sottr.android/`).
- Launcher redesign (jungle-temple, categories, Manage Graphics opens first), GitHub repo link in About, game location shown in Choose Game only.
- Gameplay verified on device at 20-28 FPS (540p/low, custom Turnip v27 A8xx) with touch gamepad overlay + HUD.
- Device proof screenshots added to `docs/screenshots/` (11 captures, 2026-12-12) and embedded in README.md/README.de.md: **Redmi Turbo 4 Pro · Snapdragon 8s Gen 4 (SM8735) · Adreno 825 · 12/256 GB · Android 17** — launcher, main menu (22 FPS), cutscenes (24–26 FPS), gameplay/climbing (18–26 FPS, GPU 84–100%, battery 34–42 °C), town (16–26 FPS).

## Unreleased — Boot bring-up (2026-12-11)

Device: Redmi Turbo 4 Pro (Xiaomi 25053RT47C) · Snapdragon 8s Gen 4 (SM8735) · Adreno 825 · 12/256 GB · Android 17.

- **Opening logos render on device** (Square Enix / Eidos Montréal / Crystal Dynamics / Nixxes), verified by screenshot + log `sottr-log-20261211-225606` (v0.3.9, 540p/low, system Vulkan fallback, JIT cache at 22,271 functions). Main menu and gameplay **not yet verified**; current crash after logos at `SteamFriends015#7`.
- Project renamed end-to-end to Shadow of the Tomb Raider: repo `Rinto02/shadow-of-the-tomb-raider-android`, package/namespace `com.sottr.android`, `SottrActivity`, `sottrjit-v4`, `sottr_config.ini`, Lara Croft face launcher icon (adaptive + all densities).
- Stable APK signing from CI secrets + auto-incrementing `versionCode`: updates install in place, game data/JIT cache preserved (no 37 GB re-copy).
- SOTTR adaptation: Steam AppID `750920`, `-nolauncher`, DX11 config seeding, EOS offline, ~345 missing imports implemented/stubbed with real semantics where boot requires (CRT, KERNEL32/USER32, MSVCP `_Mtx`/`_Cnd`/`_Thrd`, streams/locale).
- Boot fixes, in order: real VERSION info; PEB LoaderLock critical sections; MSVCP stream `setstate`/`clear`/`_Ipfx`/`sgetc` semantics (bigfile scan hang); batch Win32 (IOCP, threadpool waits, PulseEvent, overlapped results, LoadLibrary coverage, Steam/EOS offline callbacks, registry, window/message handling); `_Threadpool_chore` scheduling; SetupDi PCI display enumeration (`SPDRP_CLASS=Display`, exact HardwareID) + hex stream formatting (`setw`/`uppercase`) fixing "No display adapter installed"; in-game NxApp launcher `GetObjectW` + auto-Enter Play; `SteamUtils` language slot + NULL-safe string functions; real `D3DGetInputSignatureBlob` + D3DCompiler batch (blob parts, strip, reflection); libuv ntdll batch, `INTERNET` permission + Winsock batch (`WSAIoctl` extensions, `WSARecv`/`WSASend`, `WSAEventSelect`), `SO_PROTOCOL_INFO` getsockopt.
- Reached: D3D11 device via DXVK-Native 1.9.2b, window + swapchain (2772×1280 native / 960×448 at 540p), first `Present`, shader/input-layout creation, audio init, opening logos.
