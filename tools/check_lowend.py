#!/usr/bin/env python3
"""lowend-v1 source invariants (stdlib only, no build, not device proof).

Guards the low-end + flagship FPS batch: opt-in perf profiler, CPU
census decoupled from the FPS cap, tiered untouched defaults,
Smooth/Low-end Auto/On/Off overlay, present pacing and DXVK conf
actuals. Runs in CI before the build.
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
errs = []


def check(cond, msg):
    if not cond:
        errs.append(msg)


def read(p):
    return (ROOT / p).read_text(encoding="utf-8")


def code(src):
    src = re.sub(r"/\*.*?\*/", " ", src, flags=re.S)
    return re.sub(r"//[^\n]*", " ", src)


perf = code(read("runtime/src/perf_profile.c"))
perf_h = code(read("runtime/src/perf_profile.h"))
check('!strcmp(e, "1")' in perf, "perf profiler must be opt-in SOTTR_PERF_PROFILE=1")
check('strcmp(e, "0")' not in perf, "perf profiler always-on default is back")
check("w64_perf_on_cached" in perf_h, "cheap cached perf-enabled check missing")

misc = code(read("runtime/src/k32_misc.c"))
check("lowend ? 4 : 6" in misc, "reported CPUs must be min(online,6), low-end 4")
check("fcap >= 90" not in misc and "fcap <= 30" not in misc,
      "reported CPUs coupled to FPS cap again")
core = code(read("runtime/src/core.c"))
check("w64_reported_cpus()" in core, "PEB NumberOfProcessors must match reported CPUs")

sync = code(read("runtime/src/k32_sync.c"))
lp = sync[sync.index("w64_low_power_mode"):sync.index("sem_wait_fast")]
check("W64_LOWEND" in lp and "W64_FPS_CAP" not in lp,
      "short-spin sync must gate on low-end mode, not the FPS cap")

compat = code(read("runtime/src/sottr_compat.c"))
check("{1,2,3,0}" in compat.replace(" ", ""), "low-end preset column (shadow/LOD 0) missing")
check("W64_LOWEND" in compat, "compat must read W64_LOWEND")

java = "android/app/src/main/java/com/sottr/android/"
launcher = code(read(java + "Launcher.java"))
tier = code(read(java + "DeviceTier.java"))
activity = code(read(java + "SottrActivity.java"))
check('"perf_lowend"' in launcher, "perf_lowend pref missing")
check("lowEnd(ctx, p).effective ? 30" in launcher, "low-end overlay cap 30 missing")
check("highEnd() ? 60 : 30" in launcher, "flagship untouched cap 60 missing")
check("highEnd() ? 100 : 75" in launcher, "tiered untouched scale missing")
check('return lowEnd(ctx, p).effective ? "off" : aaMode(ctx, p)' in launcher,
      "low-end AA-off overlay missing")
check("defaults-ab-v1=low/540/75/30" not in launcher,
      "unconditional defaults-ab marker is back")
for tok in ("xclipse", "610", "615", "adreno >= 500", "13 * GIB / 2", "9 * GIB"):
    check(tok in tier, f"DeviceTier auto-detect token missing: {tok}")
check("Math.min(120, fpsCap * 2)" in activity,
      "panel refresh must be min(120, 2*cap)")
check('nativeSetenv("W64_LOWEND"' in activity, "W64_LOWEND env not set")
check("panelEarly[0] <= 1920" in activity, "low-end SGSR1 panel guard missing")

main_c = code(read("android/native/android_main.c"))
check('sync_latency = (fcap0 <= 30 && perf_on("W64_PERF_LATENCY")) ? 1 : 2' in main_c,
      "cutscene-sync-v1: maxFrameLatency must be 1 at cap<=30 with latency switch on, else 2")
check("maxFrameLatency = %d" in main_c, "maxFrameLatency conf line missing")
check("perf_on(\"W64_PERF_ASYNC\") ? 4 : 1" in main_c,
      "async compiler-thread default cap 4 missing")
check("W64_DXVK_COMPILER_THREADS" in main_c, "compiler-thread override removed")
check("max_device_memory = 1536" in main_c and "max_device_memory = 2048" in main_c,
      "low-end maxDeviceMemory 2048/1536 missing")
check("syncInterval" not in main_c, "unverified DXVK syncInterval written")
check("[lowend-v1] lowend=%s effective=%d reason=%s" in main_c,
      "lowend-v1 diagnostic line missing")
check("min_kept" in main_c and "? 4 : 2" in main_c,
      "low-end affinity guard kept>=4 missing")

winfg = code(read("gfx/winfg/winfg_presenter.cpp"))
check('cfg.perfPreset = (le && std::strcmp(le, "1") == 0) ? 2 : 1' in winfg,
      "Win-FG perfPreset=2 in low-end missing")

for rel in ("android/app/src/main/res/values/strings.xml",
            "android/app/src/main/res/values-de/strings.xml"):
    check('name="label_lowend"' in read(rel), f"label_lowend missing in {rel}")

wf = read(".github/workflows/build-lazy-apk.yml")
check("tools/check_lowend.py" in wf, "CI workflow does not run check_lowend.py")

if errs:
    print("lowend-v1 invariants FAIL:")
    for e in errs:
        print(" -", e)
    sys.exit(1)
print("lowend-v1 invariants PASS (source only, not device proof)")
