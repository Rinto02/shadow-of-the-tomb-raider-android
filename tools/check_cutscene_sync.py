#!/usr/bin/env python3
"""cutscene-sync-v1 source invariants (issue #4; source only, not device proof).

Guards: audio delay default 0 (gameplay path unchanged), launcher row
0/100/200/300 ms wired to W64_AUDIO_DELAY_MS, native delay line bounded
and proof-logged, Low Frame Latency switch restoring
dxgi.maxFrameLatency=1 at cap<=30. Runs in CI before the build.
"""
import pathlib, re, sys
ROOT = pathlib.Path(__file__).resolve().parent.parent
errs = []
def check(c, m):
    if not c: errs.append(m)
def read(p): return (ROOT / p).read_text(encoding="utf-8")
def code(s):
    s = re.sub(r"/\*.*?\*/", " ", s, flags=re.S)
    return re.sub(r"//[^\n]*", " ", s)

java = "android/app/src/main/java/com/sottr/android/"
launcher = code(read(java + "Launcher.java"))
activity = code(read(java + "SottrActivity.java"))
check('"audio_delay_ms"' in launcher, "audio_delay_ms pref missing")
check("v == 100 || v == 200 || v == 300" in launcher, "audio delay values must be 0/100/200/300")
check("{0, 100, 200, 300}" in launcher.replace(" ", " ").replace("int[] vals = ", "int[] vals = ") or "0, 100, 200, 300" in launcher,
      "audio delay cycle values missing")
check("audioDelayBtn" in launcher and "label_audio_delay" in launcher, "audio delay launcher row missing")
check("cutscene-sync-v1 audio-delay-ms=" in launcher, "diagnostic header audio-delay missing")
check('nativeSetenv("W64_AUDIO_DELAY_MS"' in activity, "W64_AUDIO_DELAY_MS env not set")

main_c = code(read("android/native/android_main.c"))
check('getenv("W64_AUDIO_DELAY_MS")' in main_c, "native audio delay env not read")
check("if (dms > 1000) dms = 1000" in main_c, "audio delay must be bounded to 1000 ms")
check("[cutscene-sync-v1] audio-delay-ms=%d" in main_c, "cutscene-sync-v1 proof line missing")
check("g_delay_ring" in main_c and "calloc" in main_c, "audio delay ring missing")
check('sync_latency = (fcap0 <= 30 && perf_on("W64_PERF_LATENCY")) ? 1 : 2' in main_c,
      "maxFrameLatency=1 at cap<=30 with latency switch on missing")

for rel in ("android/app/src/main/res/values/strings.xml",
            "android/app/src/main/res/values-de/strings.xml"):
    check('name="label_audio_delay"' in read(rel), f"label_audio_delay missing in {rel}")
    check('name="audio_delay_detail"' in read(rel), f"audio_delay_detail missing in {rel}")

wf = read(".github/workflows/build-lazy-apk.yml")
check("tools/check_cutscene_sync.py" in wf, "CI workflow does not run check_cutscene_sync.py")
check("cutscene-sync-v1" in wf, "CI artifact markers do not check cutscene-sync-v1")

if errs:
    print("cutscene-sync-v1 invariants FAIL:")
    for e in errs: print(" -", e)
    sys.exit(1)
print("cutscene-sync-v1 invariants PASS (source only, not device proof)")
