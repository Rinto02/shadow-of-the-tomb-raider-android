#pragma once
#include <stdint.h>
#include <time.h>
#ifdef __cplusplus
extern "C" {
#endif
enum {
    W64_PERF_PRESENT = 0, W64_PERF_PACER, W64_PERF_FG_SLEEP,
    W64_PERF_FENCE, W64_PERF_PRESENTER_GPU, W64_PERF_HOST_API,
    W64_PERF_COM, W64_PERF_DRAW, W64_PERF_DISPATCH, W64_PERF_FLUSH,
    W64_PERF_WAIT, W64_PERF_SLEEP_API, W64_PERF_FILE_IO,
    W64_PERF_PRESENT_HOST, W64_PERF_PRESENT_COM, W64_PERF_NCAT
};
/* Opt-in only (SOTTR_PERF_PROFILE=1): the cached flag is read inline
 * so the disabled path at every call site is one volatile load, no
 * function call / atomic / getenv. -1 = not resolved yet. */
extern volatile int w64_perf_on_cached;
int w64_perf_enabled_slow(void);
static inline int w64_perf_enabled(void) {
    int v = w64_perf_on_cached;
    return v >= 0 ? v : w64_perf_enabled_slow();
}
void w64_perf_add(int cat, uint64_t ns);
void w64_perf_frame(uint64_t now_ns);
void w64_perf_bad_present(void);
static inline uint64_t w64_perf_now_ns(void) {
    struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
    return (uint64_t)t.tv_sec * 1000000000ull + (uint64_t)t.tv_nsec;
}
#ifdef __cplusplus
}
#endif
