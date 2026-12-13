# Project: shadow-of-the-tomb-raider-android

Native Android ARM64 port-in-progress of **Shadow of the Tomb Raider** (PC Steam, AppID `750920`, DirectX 11, `-nolauncher`) for Android ARM64 (`com.sottr.android`), forked from an earlier MIT-licensed Android recompilation runtime and adapted for this game.

## Current status (2026-12-13)

- **v1.0.3, gameplay + ZeroFG frame generation + Layout A right joystick verified on device.** Layout A (2026-12-13, user confirmed camera works): both joysticks, right stick camera (XInput RX/RY), ABXY above right stick, D-pad above left stick, rectangle shoulders; right stick independently draggable/resizable (`RSTICK`), old layouts migrate. ZeroFG Off/x2/x3/x4 (off by default): log `sottr-log-20261213-153015` proves generation (`ZeroFG ready 960x448 format 37 x2`, 1201 generated @ 3694 presents, skipped 0; 30 FPS cap recommended, HUD FPS counts real frames only). v1.0.2 added 5 performance + 12 graphics-compression individual switches, defaults 540p/30 FPS, loggers off (errors only). Boots through logos, profile/privacy dialogs and main menu into gameplay; 20–28 FPS in gameplay at 540p/low (GPU-bound), ~54–60 FPS in menus. Minor visual glitches remain; FPS/heat optimization is the current focus.
- **Test device:** Redmi Turbo 4 Pro (Xiaomi 25053RT47C) · Snapdragon 8s Gen 4 (SM8735) · Adreno 825 · 12/256 GB · Android 17 (API 37). Known-good Vulkan selection: custom Turnip v27 A8xx (bundled Turnip falls back to system driver on Adreno 825).
- Proof screenshots (2026-12-12, Redmi Turbo 4 Pro / Snapdragon 8s Gen 4 / Adreno 825, HUD FPS visible: menu 22, cutscenes 24–26, gameplay 16–26 FPS): `docs/screenshots/01-launcher.jpg` … `11-town-26fps.jpg`, embedded in README.md/README.de.md.
- Never claim menu/gameplay/FPS without device evidence. Status/benchmark data inherited from the upstream fork does not apply to this game — do not re-add it to docs.
- Order of work: FPS/heat → visual glitches → audio/long-session stability.
- Diagnose from device logs + static analysis of `SOTTR.exe`; batch fixes; no guess-commits.

## Architecture

- **CPU**: Rust `iced-x86` + Cranelift ARM64 Lazy JIT (`jit/`, `libsottrjit.a`, `sottrjit-v4`) with persistent disk code cache. `SOTTR.exe` is ~38 MB / ~88,490 functions, SSE2/XMM only.
- **Graphics**: Direct3D 11 + DXGI → DXVK-Native 1.9.2b (`gfx/dxvk/`, `gfx/hp_d3d11.cpp`) → Vulkan. DXVK is only the D3D11→Vulkan layer; CPU code is native ARM64. No Wine/Box64/emulator. Optional ZeroFG frame generation (Off/x2/x3/x4, off by default, hy300leosquizz-ctrl Apache-2.0) interposes the DXVK Vulkan presenter (`gfx/dxvk/zerofg_presenter.cpp`); verified at x2 on device 2026-12-13.
- **Audio**: WASAPI (`runtime/src/wasapi.c`) → SDL3 AAudio.
- **Input**: XInput (`runtime/src/xinput.c`) + Win32 raw input (`runtime/src/user32.c`) + touch overlay (`PadView.java`).
- **Win64 runtime**: Clean-room implementations in `runtime/src/`, adapted for this game (MSVCP/UCRT semantics, SetupDi display enumeration, D3DCompiler blobs/reflection, libuv ntdll/Winsock surface, offline-faked Steam AppID `750920`, EOS offline).

## Legal & clean-room boundary

- **Zero copyrighted game files** in git or in the APK. Users supply their own legally owned PC copy (`SOTTR.exe` + `.tiger` bigfiles, ~37.8 GB import). No bundled profile: an earlier bundled `profile.dat` seed was removed (2026-12-12); the game now writes its own profile when the user confirms the profile dialog.
- Never commit `build/`, `work/`, `out/`, `third_party/`, `ref/`, `gen/`, `jit/target/`, `.exe`, `.dll`, `.pak`, `.so`, `.apk`, `.keystore`, or private LAN IPs/hostnames.
- Always run `python3 tools/audit_clean_tree.py` before committing.
- APK signing must stay stable (keystore in CI secrets) so updates install in place without re-copying game data. Do not rotate/delete those secrets.

## Build

- CI: GitHub Actions `.github/workflows/build-lazy-apk.yml` → artifact `shadow-of-the-tomb-raider-android-lazy-apk`.
- Local Docker: `./build.sh --lazy`
- Linux x86-64 host build: `sh tools/build_host_lazy.sh` → `build/host-lazy/sottr-lazy`
- Native Android `.so` only: `ANDROID_SDK=/sdk W64_LAZY_JIT=1 sh tools/build_android_so.sh`

## Android localization

- Every launcher, importer, progress, and error string must be localized in both `android/app/src/main/res/values/strings.xml` (English default) and `android/app/src/main/res/values-de/strings.xml` (German).
