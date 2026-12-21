# perf-profile-v1 (opt-in diagnostic, default OFF)

Not a performance fix. Based on v1.2.0 modern DXVK 2.7.1, with
aggregate 5-second `[perf-profile-v1]` summaries in the normal
exported log. No guest addresses or function census, no
per-frame/per-draw logging, no graphics or gameplay behavior change.
Since lowend-v1 the profiler is **opt-in**: it runs only with
`SOTTR_PERF_PROFILE=1` (e.g. via `debug.sottrrecomp.env`); unset, `0`
or any other value keeps counters and the reporter thread off, and
the disabled check at call sites is one cached-flag load. A normal
launch log therefore has no `[perf-profile-v1]` lines and the
`[lowend-v1]` header line reads `perf-profile=off`.

Measured: successful-present FPS and interval avg/p50/p95/max; DXGI
Present wall time excluding the pacer; pacer; Win-FG cadence sleep;
presenter fence waits and GPU timestamp samples; Win-FG input/output/
generated/skipped/combined fallback/upscaled deltas; inclusive host
import and native COM wall time, with real D3D11 Draw/Dispatch/Flush
API subsets; WaitFor* objects, Sleep/SleepEx/SwitchToThread, and
ReadFile/WriteFile syscalls; /proc CPU for the present guest thread,
other registered guest threads, DXVK-named threads and everything
else; context switches, present core/affinity; 100 Hz aggregate
guest-AOT/host/generic-COM state samples; existing KGSL GPU samples
and battery temperature when Android exposes it.

Limits: wall categories are inclusive, can overlap (wait/file I/O are
inside host API; draw/dispatch/flush inside COM), and thread-ms/frame
can exceed frame time. Fast register COM calls do not set the thread
registry slot, so state samples may count them as guest; exact COM
counters are separate. DXVK internal submission is only separable
when its threads are named; otherwise it is in other-thread CPU and
Present/COM wall time. Presenter GPU is only Win-FG/upscale work, not
the game's GPU frame. API draw calls are not proof of GPU draw count.
