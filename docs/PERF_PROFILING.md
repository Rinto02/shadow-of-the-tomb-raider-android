# perf-profile-v1 (diagnostic branch only)

Not a release and not a performance fix. Based on v1.2.0 modern DXVK
2.7.1, with aggregate 5-second `[perf-profile-v1]` summaries in the
normal exported log. No guest addresses or function census, no
per-frame/per-draw logging, no graphics or gameplay behavior change.
`SOTTR_PERF_PROFILE=0` disables the counters/reporter.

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
