<p align="center">
  <img src="docs/icon_512.png" width="128" alt="Shadow of the Tomb Raider Android Icon" />
</p>

# Shadow of the Tomb Raider — Android ARM64 (Lazy JIT)

**[English (README.md)](README.md)**

Eine native Android-ARM64-Portierung von **Shadow of the Tomb Raider** (PC-Steam, AppID `750920`, DirectX 11) im Aufbau — basierend auf einem On-Device-x86-64→ARM64-Cranelift-Lazy-JIT plus Clean-Room-Win64-Runtime. Ohne Wine, ohne Box64, ohne x86-Emulator und mit **null urheberrechtlich geschützten Spieldateien** im Repository oder in der APK — du stellst deine eigene, legal erworbene PC-Version bereit.

> **Rechtlicher Hinweis:** Es wird deine eigene, legal erworbene PC-Version von *Shadow of the Tomb Raider* benötigt. Die APK enthält ausschließlich Open-Source-Runtime-/JIT-Code und kompiliert Funktionen direkt auf dem Gerät aus deiner eigenen `SOTTR.exe` in einen persistenten lokalen Cache. Gestartet wird mit `-nolauncher`, DX11 ist per Config erzwungen.

## Aktueller Status (13.12.2026) — v1.0.3, GAMEPLAY + ZeroFG + LAYOUT A RECHTER JOYSTICK VERIFIZIERT

**Das Spiel ist auf echter Hardware spielbar (v1.0.3, `com.sottr.android`, Gameplay verifiziert am 12.12.2026, ZeroFG und Layout A am 13.12.2026):** Logos, Profil-/Privacy-Dialoge, Hauptmenü und Gameplay laufen. Siehe Screenshots unten als Beleg.

### Auf dem Gerät verifiziert (12.12.2026)

- **Gerät:** Redmi Turbo 4 Pro (Xiaomi 25053RT47C) · Snapdragon 8s Gen 4 (SM8735) · Adreno 825 · 12 GB RAM / 256 GB Speicher · Android 17 (API 37)
- **Build:** v1.0.3 (`com.sottr.android`), Lazy JIT, 540p/720p, Custom-Turnip-v27-A8xx-Vulkan-Treiber (bekannte gute Auswahl auf der Adreno 825; gebündeltes Turnip fällt auf den System-Treiber zurück)
- **Beleg:** 11 Geräte-Screenshots unten (`docs/screenshots/`) mit Live-HUD (FPS/CPU/GPU/Akkutemperatur)
- **Erreicht:** Logos, Profil-/Privacy-Dialoge, Hauptmenü (22 FPS), Cutscenes (24–26 FPS), Gameplay/Klettern (18–26 FPS, GPU 84–100 %, Akku 34–42 °C), Stadt (16–26 FPS)
- **ZeroFG Frame Generation (13.12.2026):** Schalter Aus / x2 / x3 / x4 (standardmäßig aus), auf dem Gerät verifiziert — Log `sottr-log-20261213-153015`: `ZeroFG ready 960x448 format 37 x2`, 1201 generierte Frames bei 3694 Presents, keine Present-Gate-Fehler. 30-FPS-Cap für gleichmäßige Generierung empfohlen; HUD-FPS zählt nur echte Frames. ZeroFG von hy300leosquizz-ctrl (Apache-2.0)
- **Layout A On-Screen-Controller (13.12.2026 verifiziert):** beide Joysticks — links Bewegung, **rechts Kamerarotation** (XInput RX/RY, vom Nutzer auf dem Gerät bestätigt), ABXY über dem rechten Stick, D-Pad über dem linken Stick, LB/LT + RB/RT Rechteck-Schultern; jeder Regler einzeln verschieb-/skalierbar
- **Performance-/Grafik-Schalter:** 5 Performance-Schalter + 12 Grafik-Kompressions-Schalter, einzeln an/aus in Graphics & Controls; Logger aus (nur Fehler)
- **Offen:** FPS-/Hitze-Optimierung (GPU-gebunden, Ruckler/Hitze bei 720p bekannt; 540p/Niedrig empfohlen), restliche Grafik-Glitches, Audioqualität, Langzeit-Stabilität

## Screenshots — Beleg auf dem Gerät (2026-12-12)

**Test device: Redmi Turbo 4 Pro (Xiaomi 25053RT47C) · Snapdragon 8s Gen 4 (SM8735) · Adreno 825 · 12 GB RAM / 256 GB storage · Android 17 (API 37).**

Echte Aufnahmen von diesem Gerät (v1.0, `com.sottr.android`). Das HUD zeigt in jedem Bild live FPS / CPU / GPU / Akkutemperatur: Hauptmenü 22 FPS, Cutscenes 24–26 FPS, Gameplay/Klettern 18–26 FPS (GPU 84–100 %, GPU-gebunden, Akku 34–42 °C), Stadt-Panorama 16 FPS.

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

## Architektur

- **CPU:** On-Device-x86-64→ARM64-Cranelift-Lazy-JIT (`jit/`, `libsottrjit.a`, `sottrjit-v4`) mit persistentem Disk-Code-Cache. Die `SOTTR.exe` ist ~38 MB groß mit ~88.490 Funktionen, nur SSE2/XMM (kein AVX), was der JIT abdeckt.
- **Grafik:** Direct3D 11 + DXGI → DXVK-Native 1.9.2b (`gfx/dxvk/`, `gfx/hp_d3d11.cpp`) → Vulkan. DXVK ist nur die D3D11→Vulkan-Übersetzungsschicht; Spiel-CPU-Code läuft als natives ARM64. Optionale ZeroFG Frame Generation (Aus / x2 / x3 / x4, standardmäßig aus) im DXVK-Vulkan-Presenter (`gfx/dxvk/zerofg_presenter.cpp`); x2 am 13.12.2026 auf dem Gerät verifiziert.
- **Audio:** WASAPI → SDL3 AAudio (Init erreicht; Qualität unverifiziert).
- **Eingabe:** XInput + Win32 Raw Input, Touch-Overlay (`PadView.java`) — im Gameplay unverifiziert.
- **Win64-Runtime:** Clean-Room-Implementierungen in `runtime/src/` (kernel32/user32/MSVCP/UCRT/Steam/EOS-offline/Bink nach Bedarf dieses Spiels). Steam wird offline gefakt (AppID `750920`); EOS läuft offline/ohne Plattform.
- **Launcher:** Spielordner-/ZIP-Import, Auflösungs-/Preset-/FPS-/Treiber-Auswahl, Custom-Vulkan-Treiber-Import, Log-Export. APKs sind stabil signiert, Updates installieren sich ohne erneutes Kopieren der Spieldaten.

## Benötigte PC-Dateien

Dein eigener PC-Installationsordner mit mindestens:
- `SOTTR.exe` (~38 MB, x86-64)
- Die `.tiger`-Bigfile-Archive (voller Import ~37,8 GB)

## Selbst bauen

CI baut die Lazy-JIT-APK über GitHub Actions (`.github/workflows/build-lazy-apk.yml`) und lädt sie als Artefakt `shadow-of-the-tomb-raider-android-lazy-apk` hoch. Lokaler Docker-Build:

```sh
./build.sh --lazy
```

Vor dem Commit den Clean-Tree-Check ausführen:

```sh
python3 tools/audit_clean_tree.py
```

## Lizenz

Originale Runtime, JIT-Glue, Android-Launcher und Tools stehen unter der [MIT-Lizenz](LICENSE). Dieses Projekt wurde von einer früheren MIT-lizenzierten Android-Rekompilierungs-Runtime geforkt und für dieses Spiel angepasst. Drittanbieter-Abhängigkeiten (`dxvk-native`, `SDL3`, `libadrenotools`, `Mesa Turnip`, `Cranelift`, `iced-x86`) behalten ihre jeweiligen Open-Source-Lizenzen. Siehe [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) und [port/RECOMP_STATUS.md](port/RECOMP_STATUS.md).
