<p align="center">
  <img src="docs/icon_512.png" width="128" alt="Shadow of the Tomb Raider Android Icon" />
</p>

# Shadow of the Tomb Raider — Android ARM64 (Lazy JIT)

**[Deutsch (README.de.md)](README.de.md)**

A native Android ARM64 port-in-progress of **Shadow of the Tomb Raider** (PC Steam, AppID `750920`, DirectX 11) built on an on-device x86-64 → ARM64 Cranelift Lazy JIT plus a clean-room Win64 runtime. No Wine, no Box64, no x86 emulator, and **zero copyrighted game files** in this repository or the APK — you supply your own legally owned PC copy.

> **Legal Notice:** You must own a legal PC copy of *Shadow of the Tomb Raider*. The APK contains only open-source runtime/JIT code and compiles functions on-device from your own `SOTTR.exe` into a persistent local cache. The game is launched with `-nolauncher` and DX11 forced in config.

## Current Status (2026-12-13) — v1.0.3, GAMEPLAY + ZeroFG + LAYOUT A RIGHT JOYSTICK VERIFIED

**The game is playable on real hardware.** v1.0.3 (package `com.sottr.android`) boots through the logos, profile/privacy dialogs and main menu into gameplay, verified on device on 2026-12-12.

### Verified on device (2026-12-12)

- **Device:** Redmi Turbo 4 Pro (Xiaomi 25053RT47C) · Snapdragon 8s Gen 4 (SM8735) · Adreno 825 · 12 GB RAM / 256 GB storage · Android 17 (API 37)
- **Build:** v1.0.3, Lazy JIT, 540p / low preset / 60 FPS cap, custom Turnip v27 A8xx Vulkan driver (known-good selection on Adreno 825; bundled Turnip falls back to the system driver)
- **Gameplay:** in-game and playing, **20–28 FPS** in gameplay scenes (GPU-bound, GPU 100%, CPU ~37%, battery ~39 °C in HUD samples), ~54–60 FPS in menus/dialogs. Minor visual glitches remain; stutter is barely noticeable once the JIT/shader caches are warm
- **Input (Layout A, verified on device 2026-12-13):** Xbox-style touch overlay with **both joysticks** — left stick movement, **right stick camera rotation** (XInput RX/RY; user confirmed camera works), ABXY diamond above the right stick, D-pad above the left stick (one bound group, weapon swap), LB/LT + RB/RT rectangle shoulders, L3/R3/View/Menu. Fully customizable: drag/resize each control independently (right stick saved as `RSTICK`), opacity; old saved layouts migrate ABXY/R3 to Layout A defaults. Real gamepad support with connected-name popup, keyboard/raw-input path working
- **Launcher:** eclipse-themed UI, 3 categories (Choose Game / Graphics & Controls / Exit), game-import state, live Vulkan/battery chips, custom Vulkan driver import, log export. APKs are stable-signed so updates install in place without re-copying game data
- **Saves/profile:** profile creation passes; saves write to the Android/media save path
- **Performance/graphics switches:** 5 individual performance switches (async shader compile, big-core affinity, low frame latency, shader/pipeline cache, light Balanced profile) + 12 graphics-compression switches (resolution scale 100/75/50%, texture/shadow quality, contact shadows, AO, SMAA, anisotropic, CAS sharpening, volumetrics, tessellation, reflections, LOD), each on/off in Graphics & Controls; defaults 540p + 30 FPS cap
- **Frame generation (2026-12-13):** ZeroFG switch (Off / x2 / x3 / x4, off by default) **verified generating frames on device** — log `sottr-log-20261213-153015` (code 1104, x2, 540p/Balanced, 60 FPS cap, system Adreno driver 512.800.75): `ZeroFG ready 960x448 format 37 x2`, generated count climbing to 1201 by 3694 presents, zero present-gate failures. In gameplay segments (~40 ms real interval) it generates ~1 frame per real frame; in 60 FPS menu segments generation stalls (extra swapchain image acquire fails while FIFO is saturated), so the 30 FPS cap is recommended for consistent frame generation. HUD FPS counts real frames only. ZeroFG by hy300leosquizz-ctrl (Apache-2.0)
- **Loggers off (errors only):** runtime/DXVK/JIT verbose logging disabled in release (opt back in with `W64_LOG=1`); crash/fatal lines kept
- **Still being worked on:** FPS/heat optimization, remaining visual glitches, audio quality, long-session stability

## Screenshots — proof on device (2026-12-12)

**Test device: Redmi Turbo 4 Pro (Xiaomi 25053RT47C) · Snapdragon 8s Gen 4 (SM8735) · Adreno 825 · 12 GB RAM / 256 GB storage · Android 17 (API 37).**

Real captures from that device (v1.0, `com.sottr.android`). The HUD in each shot shows live FPS / CPU / GPU / battery temperature: main menu 22 FPS, cutscenes 24–26 FPS, gameplay/climbing 18–26 FPS (GPU 84–100%, GPU-bound, battery 34–42 °C), town vista 16 FPS. Stutter and heat at 720p are known issues being worked on; 540p/low is the recommended preset.

| Launcher | Main menu (22 FPS) |
|---|---|
| ![Launcher](docs/screenshots/01-launcher.jpg) | ![Main menu](docs/screenshots/02-main-menu-22fps.jpg) |
| Cutscene (24 FPS) | Cutscene (26 FPS) |
| ![Cutscene](docs/screenshots/03-cutscene-24fps.jpg) | ![Cutscene](docs/screenshots/04-cutscene-26fps.jpg) |
| Gameplay (24 FPS) | Gameplay (26 FPS) |
| ![Gameplay](docs/screenshots/05-gameplay-24fps.jpg) | ![Gameplay](docs/screenshots/06-gameplay-26fps.jpg) |
| Climb (22 FPS) | Axe climb (22 FPS) |
| ![Climb](docs/screenshots/07-climb-22fps.jpg) | ![Axe climb](docs/screenshots/08-axe-climb-22fps.jpg) |
| Rock climb (18 FPS) | Town vista (16 FPS) |
| ![Rock climb](docs/screenshots/09-rock-climb-18fps.jpg) | ![Town](docs/screenshots/10-town-16fps.jpg) |
| Town gameplay (26 FPS) | |
| ![Town gameplay](docs/screenshots/11-town-26fps.jpg) | |

### Boot progress timeline (2026-12-11 → 2026-12-12)

Each step was found from device logs + static analysis of `SOTTR.exe`, fixed, and re-tested on the device above:

1. Version-info check (`GetFileVersionInfo`/`VerQueryValue`) — real VERSION implementation
2. PEB LoaderLock NULL crash — real critical sections
3. D3D11 device created via DXVK-Native 1.9.2b
4. DLC/bigfile scan hang — MSVCP stream `setstate`/`clear`, `_Ipfx`, `sgetc`/`snextc` semantics
5. `_Schedule_chore` PPL task crash — non-polymorphic `_Threadpool_chore` handling
6. "No display adapter installed" exit — SetupDi PCI enumeration (`SPDRP_CLASS=Display`, exact HardwareID match) and hex stream formatting (`setw`/`uppercase`) so the game constructs the correct adapter ID
7. In-game NxApp launcher bitmap gate — real `GetObjectW` + auto-Enter (Play)
8. Game window + swapchain created; Steam language NULL crash fixed (`SteamUtils` returns `"english"`)
9. Shader crash — real `D3DGetInputSignatureBlob` + D3DCompiler batch (blob parts, strip, reflection)
10. libuv fatal errors — missing ntdll entry points, `INTERNET` permission, `SO_PROTOCOL_INFO` getsockopt
11. Opening logos rendered; SteamFriends/locale/profile-dialog blockers fixed in batch
12. Input: window-activation gate (`WM_NCACTIVATE`) was dropping raw keyboard input; original Xbox controller enumeration (XUSB/HID/WGI/XInput) completed
13. Profile: correct SteamID folder, Android/media save routing, stream-read (`xsgetn`) fix so `profile.dat` actually loads
14. **Main menu and gameplay reached (2026-12-12)** — v1.0 with redesigned launcher, customizable touch controller, and package `com.sottr.android`

## Architecture

- **CPU:** On-device x86-64 → ARM64 Cranelift Lazy JIT (`jit/`, `libsottrjit.a`, `sottrjit-v4`) with persistent disk code cache. `SOTTR.exe` is ~38 MB with ~88,490 functions, SSE2/XMM only (no AVX), which the JIT covers. Functions compile as the game reaches them; the cache persists across launches and APK updates.
- **Graphics:** Direct3D 11 + DXGI → DXVK-Native 1.9.2b (`gfx/dxvk/`, `gfx/hp_d3d11.cpp`) → Vulkan. DXVK is only the D3D11→Vulkan translation layer; game CPU code runs as native ARM64. Optional ZeroFG frame generation (Off / x2 / x3 / x4, off by default) interposes the DXVK Vulkan presenter (`gfx/dxvk/zerofg_presenter.cpp`); verified generating at x2 on device 2026-12-13 (see above)
- **Audio:** WASAPI → SDL3 AAudio (working in gameplay; quality still being tuned).
- **Input:** XInput + Windows.Gaming.Input + Win32 raw input, customizable touch overlay (`PadView.java`), real gamepad support with connected-name popup.
- **Win64 runtime:** Clean-room implementations in `runtime/src/` (kernel32/user32/MSVCP/UCRT/Steam/EOS-offline/Bink stubs and semantics as needed by this game). Steam is faked offline (AppID `750920`); EOS runs offline/no-platform.
- **Launcher:** Eclipse-themed UI with 3 categories (Choose Game / Graphics & Controls / Exit); import game folder/ZIP, resolution/preset/FPS/HUD, Vulkan driver selection + custom driver import, gamepad/touch-controller customization, log export. APKs are stable-signed so updates install in place without re-copying game data.

## Required PC Files

Your own PC install folder containing at minimum:
- `SOTTR.exe` (~38 MB, x86-64)
- The `.tiger` bigfile archives (full import is ~37.8 GB)

## Building from Source

CI builds the Lazy JIT APK via GitHub Actions (`.github/workflows/build-lazy-apk.yml`) and uploads it as the `shadow-of-the-tomb-raider-android-lazy-apk` artifact. Local Docker build:

```sh
./build.sh --lazy
```

Run the clean-tree check before committing:

```sh
python3 tools/audit_clean_tree.py
```

## License

Original runtime, JIT glue, Android launcher, and tools are licensed under the [MIT License](LICENSE). This project was forked from an earlier MIT-licensed Android recompilation runtime and adapted for this game. Third-party dependencies fetched at build time (`dxvk-native`, `SDL3`, `libadrenotools`, `Mesa Turnip`, `Cranelift`, `iced-x86`) retain their respective open-source licenses. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

See [port/RECOMP_STATUS.md](port/RECOMP_STATUS.md) for the verification ledger.
