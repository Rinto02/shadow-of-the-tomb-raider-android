/* perf-profile-v1: opt-in diagnostic only (SOTTR_PERF_PROFILE=1;
 * default OFF so release play pays no counters/reporter), aggregate counters.
 * No guest addresses, function census, per-frame or per-draw logging.
 * Boundary wall times are inclusive and may span threads; thread CPU
 * comes from /proc. A 100 Hz state sample says whether registered
 * guest threads were in AOT code, a host import, or generic COM.
 * Fast register COM calls do not set the registry slot, so that sample
 * can count them as guest; exact COM wall counters are reported too. */
#define _GNU_SOURCE
#include "w64.h"
#include "perf_profile.h"
#include <ctype.h>
#include <dirent.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <unistd.h>

static _Atomic uint64_t g_ns[W64_PERF_NCAT], g_n[W64_PERF_NCAT];
static _Atomic uint64_t g_bad;
static _Atomic int g_present_tid;
static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static uint64_t g_intervals[2048];
static int g_nintervals;
static uint64_t g_frames, g_last_frame;
static _Atomic int g_started;

extern int w64_perf_guest_tids(int *out, int max) __attribute__((weak));
extern void w64_perf_sample_state(int present_tid, uint64_t out[7]) __attribute__((weak));
extern void sottr_perf_winfg_snapshot(uint64_t out[6]) __attribute__((weak));
extern void sottr_perf_gpu_samples(uint64_t *busy, uint64_t *samples) __attribute__((weak));

volatile int w64_perf_on_cached = -1;
int w64_perf_enabled_slow(void)
{
    const char *e = getenv("SOTTR_PERF_PROFILE");
    int v = (e && !strcmp(e, "1")) ? 1 : 0; /* opt-in; unset/0/other = off */
    w64_perf_on_cached = v;
    return v;
}
void w64_perf_add(int cat, uint64_t ns)
{
    if (!w64_perf_enabled() || cat < 0 || cat >= W64_PERF_NCAT) return;
    atomic_fetch_add_explicit(&g_ns[cat], ns, memory_order_relaxed);
    atomic_fetch_add_explicit(&g_n[cat], 1, memory_order_relaxed);
    if (cat == W64_PERF_HOST_API || cat == W64_PERF_COM) {
        static __thread int tid;
        if (!tid) tid = (int)gettid();
        if (tid == atomic_load_explicit(&g_present_tid, memory_order_relaxed)) {
            int s = cat == W64_PERF_HOST_API ? W64_PERF_PRESENT_HOST : W64_PERF_PRESENT_COM;
            atomic_fetch_add_explicit(&g_ns[s], ns, memory_order_relaxed);
            atomic_fetch_add_explicit(&g_n[s], 1, memory_order_relaxed);
        }
    }
}
void w64_perf_bad_present(void) { atomic_fetch_add_explicit(&g_bad, 1, memory_order_relaxed); }

static const char *env_or(const char *n, const char *d)
{ const char *e = getenv(n); return e && *e ? e : d; }
static int cmp_u64(const void *a, const void *b)
{ uint64_t x = *(const uint64_t *)a, y = *(const uint64_t *)b; return x < y ? -1 : x > y; }
static double ms(uint64_t ns) { return ns / 1e6; }
static double per_frame(uint64_t ns, uint64_t f) { return f ? ns / 1e6 / (double)f : 0; }

typedef struct { int tid; uint64_t ticks, vol, nonvol; } prev_t;
static prev_t g_prev[512];
static int g_nprev;

static uint64_t status_num(const char *path, const char *key)
{
    FILE *f = fopen(path, "r"); if (!f) return 0;
    char line[256]; uint64_t v = 0;
    while (fgets(line, sizeof line, f))
        if (!strncmp(line, key, strlen(key))) { v = strtoull(line + strlen(key), NULL, 10); break; }
    fclose(f); return v;
}
static double battery_c(void)
{
    const char *p[] = {"/sys/class/power_supply/battery/temp",
                       "/sys/class/power_supply/battery/temperature", NULL};
    for (int i = 0; p[i]; i++) {
        FILE *f = fopen(p[i], "r"); if (!f) continue;
        long v = -1; if (fscanf(f, "%ld", &v) != 1) v = -1; fclose(f);
        if (v > 0) return v > 100 ? v / 10.0 : v;
    }
    return -1;
}

typedef struct {
    double cpu_ms[4]; /* present, other guest, dxvk-named, other */
    uint64_t vol, nonvol;
    int threads, guest_threads, dxvk_threads, present_cpu, top_tid;
    double top_ms; char top_comm[32], top_role[16];
    unsigned long affinity;
} cpu_t;

static void scan_cpu(cpu_t *r)
{
    memset(r, 0, sizeof *r); r->present_cpu = -1;
    int guests[256]; int ng = w64_perf_guest_tids ? w64_perf_guest_tids(guests, 256) : 0;
    int present = atomic_load(&g_present_tid);
    long hz = sysconf(_SC_CLK_TCK); if (hz <= 0) hz = 100;
    DIR *d = opendir("/proc/self/task"); if (!d) return;
    prev_t next[512]; int nnext = 0;
    struct dirent *e;
    while ((e = readdir(d)) != NULL) {
        if (!isdigit((unsigned char)e->d_name[0])) continue;
        int tid = atoi(e->d_name);
        char path[128], buf[1024], comm[32] = "?";
        snprintf(path, sizeof path, "/proc/self/task/%d/stat", tid);
        FILE *f = fopen(path, "r"); if (!f) continue;
        if (!fgets(buf, sizeof buf, f)) { fclose(f); continue; }
        fclose(f);
        char *lp = strchr(buf, '('), *rp = strrchr(buf, ')');
        if (!lp || !rp || rp <= lp) continue;
        size_t cl = (size_t)(rp - lp - 1); if (cl >= sizeof comm) cl = sizeof comm - 1;
        memcpy(comm, lp + 1, cl); comm[cl] = 0;
        for (size_t i = 0; comm[i]; i++) if (comm[i] == ' ' || comm[i] == '\n') comm[i] = '_';
        char *save = NULL, *tok = strtok_r(rp + 2, " ", &save);
        uint64_t ut = 0, st = 0; int cpu = -1;
        for (int i = 0; tok; i++, tok = strtok_r(NULL, " ", &save)) {
            if (i == 11) ut = strtoull(tok, NULL, 10);
            else if (i == 12) st = strtoull(tok, NULL, 10);
            else if (i == 36) cpu = atoi(tok);
        }
        snprintf(path, sizeof path, "/proc/self/task/%d/status", tid);
        uint64_t vol = status_num(path, "voluntary_ctxt_switches:");
        uint64_t non = status_num(path, "nonvoluntary_ctxt_switches:");
        if (nnext < 512) next[nnext++] = (prev_t){tid, ut + st, vol, non};
        prev_t *old = NULL;
        for (int i = 0; i < g_nprev; i++) if (g_prev[i].tid == tid) old = &g_prev[i];
        if (!old) continue; /* first sighting: baseline only, never lifetime CPU */
        int is_guest = 0;
        for (int i = 0; i < ng; i++) if (guests[i] == tid) is_guest = 1;
        int is_dxvk = strstr(comm, "dxvk") || strstr(comm, "DXVK");
        int role = tid == present ? 0 : is_guest ? 1 : is_dxvk ? 2 : 3;
        const char *rn[] = {"present", "guest", "dxvk", "other"};
        double cpu_ms = ut + st >= old->ticks ? (double)(ut + st - old->ticks) * 1000.0 / hz : 0;
        r->cpu_ms[role] += cpu_ms; r->threads++;
        if (is_guest) r->guest_threads++;
        if (is_dxvk) r->dxvk_threads++;
        if (vol >= old->vol) r->vol += vol - old->vol;
        if (non >= old->nonvol) r->nonvol += non - old->nonvol;
        if (tid == present) r->present_cpu = cpu;
        if (cpu_ms > r->top_ms) {
            r->top_ms = cpu_ms; r->top_tid = tid;
            snprintf(r->top_comm, sizeof r->top_comm, "%s", comm);
            snprintf(r->top_role, sizeof r->top_role, "%s", rn[role]);
        }
    }
    closedir(d);
    memcpy(g_prev, next, sizeof(prev_t) * (size_t)nnext); g_nprev = nnext;
#ifdef __linux__
    cpu_set_t set;
    if (present > 0 && sched_getaffinity(present, sizeof set, &set) == 0)
        for (int i = 0; i < 32; i++) if (CPU_ISSET(i, &set)) r->affinity |= 1ul << i;
#endif
}

static void *reporter(void *arg)
{
    (void)arg;
    w64_log_error("[perf-profile-v1] START diagnostic=1 window=5s render=%s surface=%s preset=%s aa=%s cap=%s winfg=%s upscale=%s sharpen=%s driver=%s actual=%s driver-name=%s affinity-setting=%s async=%s latency=%s",
        env_or("W64_RENDER_SIZE","?"), env_or("SOTTR_SURFACE_SIZE","render"),
        env_or("W64_GFX_PRESET","?"), env_or("W64_AA_MODE","?"), env_or("W64_FPS_CAP","?"),
        env_or("SOTTR_WINFG","0"), env_or("SOTTR_UPSCALE","off"), env_or("SOTTR_UPSCALE_SHARP","default"),
        env_or("SOTTR_VK_DRIVER","?"), env_or("SOTTR_VK_DRIVER_ACTUAL","?"),
        env_or("SOTTR_VK_DRIVER_NAME","-"), env_or("W64_PERF_AFFINITY","?"),
        env_or("W64_PERF_ASYNC","?"), env_or("W64_PERF_LATENCY","?"));
    uint64_t win0 = w64_perf_now_ns(), state[7] = {0};
    uint64_t fg0[6] = {0}, gpu_busy0 = 0, gpu_n0 = 0;
    if (sottr_perf_winfg_snapshot) sottr_perf_winfg_snapshot(fg0);
    if (sottr_perf_gpu_samples) sottr_perf_gpu_samples(&gpu_busy0, &gpu_n0);
    cpu_t discard; scan_cpu(&discard); /* CPU baseline */
    for (int i = 0; i < W64_PERF_NCAT; i++) { atomic_exchange(&g_ns[i], 0); atomic_exchange(&g_n[i], 0); }
    atomic_exchange(&g_bad, 0);
    pthread_mutex_lock(&g_mu); g_frames = 0; g_nintervals = 0; pthread_mutex_unlock(&g_mu);
    win0 = w64_perf_now_ns();
    unsigned window = 0;
    for (;;) {
        struct timespec ts = {0, 10000000}; nanosleep(&ts, NULL);
        if (w64_perf_sample_state) {
            uint64_t s[7] = {0};
            w64_perf_sample_state(atomic_load(&g_present_tid), s);
            for (int i = 0; i < 7; i++) state[i] += s[i];
        }
        uint64_t now = w64_perf_now_ns();
        if (now - win0 < 5000000000ull) continue;
        double secs = (now - win0) / 1e9; win0 = now; window++;
        pthread_mutex_lock(&g_mu);
        uint64_t frames = g_frames; g_frames = 0;
        int ni = g_nintervals; g_nintervals = 0;
        uint64_t iv[2048]; memcpy(iv, g_intervals, sizeof(uint64_t) * (size_t)ni);
        pthread_mutex_unlock(&g_mu);
        qsort(iv, (size_t)ni, sizeof *iv, cmp_u64);
        uint64_t sum = 0; for (int i = 0; i < ni; i++) sum += iv[i];
        uint64_t ns[W64_PERF_NCAT], n[W64_PERF_NCAT];
        for (int i = 0; i < W64_PERF_NCAT; i++) {
            ns[i] = atomic_exchange(&g_ns[i], 0); n[i] = atomic_exchange(&g_n[i], 0);
        }
        uint64_t bad = atomic_exchange(&g_bad, 0);
        cpu_t c; scan_cpu(&c);
        uint64_t fg[6] = {0}; if (sottr_perf_winfg_snapshot) sottr_perf_winfg_snapshot(fg);
        uint64_t fgd[6]; for (int i = 0; i < 6; i++) fgd[i] = fg[i] >= fg0[i] ? fg[i] - fg0[i] : 0;
        memcpy(fg0, fg, sizeof fg);
        uint64_t gb = 0, gn = 0; if (sottr_perf_gpu_samples) sottr_perf_gpu_samples(&gb, &gn);
        double gpu = gn > gpu_n0 ? 100.0 * (double)(gb - gpu_busy0) / (double)(gn - gpu_n0) : -1;
        gpu_busy0 = gb; gpu_n0 = gn;
        w64_log_error("[perf-profile-v1] w=%u secs=%.2f frames=%llu bad=%llu fps=%.2f interval-ms avg=%.2f p50=%.2f p95=%.2f max=%.2f | ms/frame present=%.3f pacer=%.3f fg-sleep=%.3f fence=%.3f presenter-gpu=%.3f gpu-samples=%llu | fg input=%llu output=%llu generated=%llu skipped=%llu fallback=%llu upscaled=%llu | gpu-pct=%.1f battery-c=%.1f render=%s preset=%s aa=%s cap=%s winfg=%s upscale=%s actual=%s",
            window, secs, (unsigned long long)frames, (unsigned long long)bad,
            secs ? frames / secs : 0, ni ? ms(sum / (uint64_t)ni) : 0,
            ni ? ms(iv[ni/2]) : 0, ni ? ms(iv[(int)(ni*0.95) < ni ? (int)(ni*0.95) : ni-1]) : 0,
            ni ? ms(iv[ni-1]) : 0,
            per_frame(ns[W64_PERF_PRESENT],frames), per_frame(ns[W64_PERF_PACER],frames),
            per_frame(ns[W64_PERF_FG_SLEEP],frames), per_frame(ns[W64_PERF_FENCE],frames),
            n[W64_PERF_PRESENTER_GPU] ? ms(ns[W64_PERF_PRESENTER_GPU]/n[W64_PERF_PRESENTER_GPU]) : 0,
            (unsigned long long)n[W64_PERF_PRESENTER_GPU],
            (unsigned long long)fgd[0],(unsigned long long)fgd[1],(unsigned long long)fgd[2],
            (unsigned long long)fgd[3],(unsigned long long)fgd[4],(unsigned long long)fgd[5],
            gpu, battery_c(), env_or("W64_RENDER_SIZE","?"), env_or("W64_GFX_PRESET","?"),
            env_or("W64_AA_MODE","?"), env_or("W64_FPS_CAP","?"), env_or("SOTTR_WINFG","0"),
            env_or("SOTTR_UPSCALE","off"), env_or("SOTTR_VK_DRIVER_ACTUAL","?"));
        w64_log_error("[perf-profile-v1] w=%u thread-ms/frame host-api=%.3f(%llu) com=%.3f(%llu) draw=%.3f(%llu) dispatch=%.3f(%llu) flush=%.3f(%llu) wait=%.3f(%llu) sleep-api=%.3f(%llu) file-io=%.3f(%llu) present-host=%.3f present-com=%.3f | cpu-ms/frame present=%.3f guest=%.3f dxvk-named=%.3f other=%.3f threads=%d guest-threads=%d dxvk-threads=%d top=%s/%s/%.1fms present-core=%d affinity=%#lx ctxt=%llu+%llu | samples guest-aot=%llu host=%llu com-generic=%llu present-aot=%llu present-host=%llu present-com=%llu present-missing=%llu",
            window,
            per_frame(ns[W64_PERF_HOST_API],frames),(unsigned long long)n[W64_PERF_HOST_API],
            per_frame(ns[W64_PERF_COM],frames),(unsigned long long)n[W64_PERF_COM],
            per_frame(ns[W64_PERF_DRAW],frames),(unsigned long long)n[W64_PERF_DRAW],
            per_frame(ns[W64_PERF_DISPATCH],frames),(unsigned long long)n[W64_PERF_DISPATCH],
            per_frame(ns[W64_PERF_FLUSH],frames),(unsigned long long)n[W64_PERF_FLUSH],
            per_frame(ns[W64_PERF_WAIT],frames),(unsigned long long)n[W64_PERF_WAIT],
            per_frame(ns[W64_PERF_SLEEP_API],frames),(unsigned long long)n[W64_PERF_SLEEP_API],
            per_frame(ns[W64_PERF_FILE_IO],frames),(unsigned long long)n[W64_PERF_FILE_IO],
            per_frame(ns[W64_PERF_PRESENT_HOST],frames), per_frame(ns[W64_PERF_PRESENT_COM],frames),
            frames?c.cpu_ms[0]/frames:0, frames?c.cpu_ms[1]/frames:0,
            frames?c.cpu_ms[2]/frames:0, frames?c.cpu_ms[3]/frames:0,
            c.threads,c.guest_threads,c.dxvk_threads,c.top_role,c.top_comm,c.top_ms,
            c.present_cpu,c.affinity,(unsigned long long)c.vol,(unsigned long long)c.nonvol,
            (unsigned long long)state[0],(unsigned long long)state[1],(unsigned long long)state[2],
            (unsigned long long)state[3],(unsigned long long)state[4],(unsigned long long)state[5],
            (unsigned long long)state[6]);
        memset(state, 0, sizeof state);
    }
    return NULL;
}

void w64_perf_frame(uint64_t now_ns)
{
    if (!w64_perf_enabled()) return;
    atomic_store_explicit(&g_present_tid, (int)gettid(), memory_order_relaxed);
    pthread_mutex_lock(&g_mu);
    if (g_last_frame && now_ns > g_last_frame && g_nintervals < 2048)
        g_intervals[g_nintervals++] = now_ns - g_last_frame;
    g_last_frame = now_ns; g_frames++;
    pthread_mutex_unlock(&g_mu);
    int expected = 0;
    if (atomic_compare_exchange_strong(&g_started, &expected, 1)) {
        pthread_t th;
        if (pthread_create(&th, NULL, reporter, NULL) == 0) pthread_detach(th);
        else w64_log_error("[perf-profile-v1] FAILED reporter thread");
    }
}
