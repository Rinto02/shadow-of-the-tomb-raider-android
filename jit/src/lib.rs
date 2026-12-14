//! Clean-room `libsottrjit.a` entrypoint: on-device x86-64 -> ARM64/x86-64 Cranelift AOT
//! (on-device precompile of the user's imported image, then locked;
//! no JIT during gameplay) for multi-module Win64 PE images (zero copyrighted game bytes).

pub mod arena;
pub mod cache;
pub mod cpu;
pub mod decoder;
pub mod lower;
pub mod lower_ext;
pub mod memory;
pub mod sha256;

use crate::arena::{CodeTable, WxArena};
use crate::cache::{DiskCache, FLAG_EH};
use crate::cpu::*;
use crate::decoder::MappedPe;
use core::ffi::{c_char, c_void, CStr};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{OnceLock, RwLock};

struct JitEngine {
    images: RwLock<Vec<MappedPe>>,
    nt_table: CodeTable,
    arena: WxArena,
    cache: RwLock<Option<DiskCache>>,
    compiled_count: AtomicU64,
    cache_loaded_count: AtomicU64,
    /// AOT-only: once locked, unharvested targets trap/log, never compile.
    aot_locked: AtomicBool,
    aot_miss_count: AtomicU64,
    /// Boot-overlay progress for the current precompile batch.
    aot_done: AtomicU64,
    aot_total: AtomicU64,
}

impl JitEngine {
    fn new() -> Self {
        Self {
            images: RwLock::new(Vec::new()),
            nt_table: CodeTable::new(),
            arena: WxArena::new(),
            cache: RwLock::new(None),
            compiled_count: AtomicU64::new(0),
            cache_loaded_count: AtomicU64::new(0),
            aot_locked: AtomicBool::new(false),
            aot_miss_count: AtomicU64::new(0),
            aot_done: AtomicU64::new(0),
            aot_total: AtomicU64::new(0),
        }
    }

    #[inline(always)]
    pub(crate) fn nt_fast_lookup(&self, target: u64) -> Option<(SeNtFn64, bool)> {
        if let Some(hit) = self.nt_table.get_tagged(target) {
            return Some(hit);
        }
        self.find_or_compile(target)
    }

    fn find_or_compile(&self, target: u64) -> Option<(SeNtFn64, bool)> {
        if let Some(hit) = self.nt_table.get_tagged(target) {
            return Some(hit);
        }
        if self.aot_locked.load(Ordering::Acquire) {
            // HLE sentinel slots (runtime HLE_BASE 0xE5E30000, 0x10000
            // slots x 8 bytes, w64.h/w64_gen.h) are import calls the C
            // dispatch() handles; logging them as AOT misses is noise.
            if (0xE5E3_0000..0xE5E3_0000 + 0x8_0000).contains(&target) {
                return None;
            }
            let n = self.aot_miss_count.fetch_add(1, Ordering::Relaxed) + 1;
            if n <= 50 {
                eprintln!("[aot] MISS unharvested target=0x{target:x} miss#{n} (AOT-only, no JIT fallback)");
            }
            return None;
        }
        self.compile_target(target)
    }

    /// Compile/cache-hit every target in parallel; a bad speculative
    /// target is skipped and counted, never failing the batch. Bounded
    /// at 6 workers (Cranelift state per worker is the peak-RAM term;
    /// decode-only harvest closure may use more) in 256-target claims.
    fn compile_targets(&self, targets: &[u64]) -> (usize, usize) {
        let total = targets.len();
        self.aot_done.store(0, Ordering::Relaxed);
        self.aot_total.store(total as u64, Ordering::Relaxed);
        let next = AtomicUsize::new(0);
        let ok = AtomicUsize::new(0);
        let fail = AtomicUsize::new(0);
        let jobs = std::thread::available_parallelism().map(|n| n.get()).unwrap_or(4).clamp(1, 6);
        std::thread::scope(|scope| {
            for _ in 0..jobs {
                scope.spawn(|| loop {
                    let start = next.fetch_add(256, Ordering::Relaxed);
                    if start >= total { break; }
                    let chunk = &targets[start..(start + 256).min(total)];
                    for &t in chunk {
                        if self.nt_table.get_tagged(t).is_some() || self.compile_target(t).is_some() {
                            ok.fetch_add(1, Ordering::Relaxed);
                        } else {
                            fail.fetch_add(1, Ordering::Relaxed);
                        }
                    }
                    let prev = self.aot_done.fetch_add(chunk.len() as u64, Ordering::Relaxed);
                    let done = prev + chunk.len() as u64;
                    if prev / 8192 != done / 8192 {
                        eprintln!("[aot] precompile {done}/{total}");
                    }
                });
            }
        });
        (ok.load(Ordering::Relaxed), fail.load(Ordering::Relaxed))
    }

    /// Precompile every harvested target of all loaded images, then
    /// lock: gameplay runs pure AOT, misses trap/log by name.
    fn precompile_all_and_lock(&self) {
        let mut targets: Vec<u64> = Vec::new();
        {
            let imgs = self.images.read().unwrap();
            for pe in imgs.iter() {
                targets.extend(pe.harvest_targets());
            }
        }
        targets.sort_unstable();
        targets.dedup();
        let total = targets.len();
        let cached = self.cache_loaded_count.load(Ordering::Relaxed);
        eprintln!("[aot] aot=on-device-v2 aot-harvest-v2 precompile start targets={total} cache_loaded={cached} cache=v{} (logical+CHAININFO+entry/runtime-entry+exports/TLS+direct-closure+jump-tables+blind-RVA-runs+EH/FH3/FH4/SEH+setjmp-resume+leaves/padding+vtable/RTTI/data/TLS-ptrs+reloc+loadcfg/CFG/longjmp+CRT-arrays-via-ptrs+exec-sections+mid-function; AOT-only, no JIT during gameplay)", cache::CACHE_VERSION);
        let (ok, fail) = self.compile_targets(&targets);
        self.aot_locked.store(true, Ordering::Release);
        eprintln!("[aot] precompile done ok={ok} fail={fail} total={total} locked=1");
        let (caps, tso, lrcpc, ldapr) = lower::cpu_perf_v2_stats();
        eprintln!("[cpu] cpu-perf-v2 caps=c{caps} tso=t{tso} lrcpc={} ldar->ldapr={ldapr} (in-memory rewrite; 0 with lrcpc=1 means it did not match Cranelift output)", lrcpc as u32);
    }

    fn compile_target(&self, target: u64) -> Option<(SeNtFn64, bool)> {
        if let Some(hit) = self.nt_table.get_tagged(target) {
            return Some(hit);
        }

        let imgs = self.images.read().unwrap();
        let pe = imgs.iter().find(|p| p.contains_code(target))?;
        let has_eh = pe.is_eh_entry(target);
        let cacheable = pe.cacheable;

        let decoded = match decoder::decode_function(pe, target, 0) {
            Ok(d) => d,
            Err(e) => {
                eprintln!("[jit] decode_err target=0x{target:x} err={e}");
                return None;
            }
        };

        let compiled = match lower::compile_function(&decoded, 0, true) {
            Ok(c) => c,
            Err(e) => {
                eprintln!("[jit] compile_err target=0x{target:x} err={e}");
                return None;
            }
        };

        // Persist unpatched template bytes + relocs before patching. Only
        // the main image: the cache file is keyed by its hash+size, so a
        // guest DLL record there could go stale when only the DLL changes.
        if cacheable { if let Ok(cache_guard) = self.cache.read() {
            if let Some(ref dc) = *cache_guard {
                let flags = if has_eh { FLAG_EH } else { 0 };
                dc.append(target, flags, &compiled);
            }
        } }

        let mut patched = compiled.bytes;
        if let Err(e) = lower::patch_relocs(&mut patched, &compiled.relocs) {
            eprintln!("[jit] reloc_err target=0x{target:x} err={e}");
            return None;
        }

        // Concurrent-safe W^X emit: never toggles PROT_EXEC off any page with live code.
        let ptr = match self.arena.emit_live(&patched) {
            Ok(p) => p,
            Err(e) => {
                eprintln!("[jit] arena_err target=0x{target:x} err={e}");
                return None;
            }
        };

        let func: SeNtFn64 = unsafe { core::mem::transmute(ptr) };
        self.nt_table.insert_tagged(target, func, has_eh);
        self.compiled_count.fetch_add(1, Ordering::Relaxed);
        Some((func, has_eh))
    }
}

static ENGINE: OnceLock<JitEngine> = OnceLock::new();

fn engine() -> &'static JitEngine {
    ENGINE.get_or_init(JitEngine::new)
}

#[inline(always)]
pub(crate) fn nt_fast_lookup_global(entry: u64) -> Option<(SeNtFn64, bool)> {
    engine().nt_fast_lookup(entry)
}

// ============================================================================
// Clean-room C ABI (`runtime/src/w64_jit.h`)
// ============================================================================

#[no_mangle]
pub unsafe extern "C" fn w64_jit_lookup_host_pc(host_pc: usize, off_out: *mut usize) -> u64 {
    if let Some(eng) = ENGINE.get() {
        let (va, off) = eng.nt_table.lookup_host_pc(host_pc);
        if !off_out.is_null() {
            *off_out = off;
        }
        return va;
    }
    0
}

#[no_mangle]
pub unsafe extern "C" fn w64_jit_set_eh_hook(eh_call_fn: *mut c_void) {
    memory::EH_CALL_HOOK.store(eh_call_fn, Ordering::Release);
}

#[no_mangle]
pub unsafe extern "C" fn w64_jit_init(
    image_base: u64,
    image_bytes: *const u8,
    image_size: usize,
    cache_dir: *const c_char,
    runtime_entry: u64,
) -> i32 {
    if image_bytes.is_null() || image_size == 0 {
        return -1;
    }
    let eng = engine();
    let mut pe = MappedPe::from_memory(image_base, image_bytes, image_size);
    pe.runtime_entry_va = runtime_entry;
    pe.cacheable = true;
    let pe_slice = core::slice::from_raw_parts(image_bytes, image_size);
    /* Hash the first executable (.text) section only so runtime IAT patching with
     * host ASLR data-import addresses never invalidates the persistent disk cache. */
    let mut hash_slice = pe_slice;
    if pe_slice.len() >= 0x40 {
        let pe_off = u32::from_le_bytes([pe_slice[0x3c], pe_slice[0x3d], pe_slice[0x3e], pe_slice[0x3f]]) as usize;
        if pe_off + 24 <= pe_slice.len() {
            let nsecs = u16::from_le_bytes([pe_slice[pe_off + 6], pe_slice[pe_off + 7]]) as usize;
            let opt_sz = u16::from_le_bytes([pe_slice[pe_off + 20], pe_slice[pe_off + 21]]) as usize;
            let sec_base = pe_off + 24 + opt_sz;
            for i in 0..nsecs {
                let so = sec_base + i * 40;
                if so + 40 > pe_slice.len() { break; }
                let ch = u32::from_le_bytes([pe_slice[so + 36], pe_slice[so + 37], pe_slice[so + 38], pe_slice[so + 39]]);
                if (ch & 0x2000_0000) != 0 {
                    let vs = u32::from_le_bytes([pe_slice[so + 8], pe_slice[so + 9], pe_slice[so + 10], pe_slice[so + 11]]) as usize;
                    let va = u32::from_le_bytes([pe_slice[so + 12], pe_slice[so + 13], pe_slice[so + 14], pe_slice[so + 15]]) as usize;
                    let end = va.saturating_add(vs).min(pe_slice.len());
                    if end > va {
                        hash_slice = &pe_slice[va..end];
                        break;
                    }
                }
            }
        }
    }
    let pe_sha16 = sha256::sha256_hex_prefix(hash_slice, 8);

    eng.nt_table.clear();
    let cache_dir_str = if !cache_dir.is_null() {
        CStr::from_ptr(cache_dir).to_str().unwrap_or("")
    } else {
        ""
    };
    let (dc, loaded) = DiskCache::open_and_load(
        cache_dir_str,
        &pe_sha16,
        image_size as u64,
        &eng.arena,
        &eng.nt_table,
    );
    eng.cache_loaded_count.store(loaded as u64, Ordering::Relaxed);
    *eng.cache.write().unwrap() = dc;
    {
        let mut imgs = eng.images.write().unwrap();
        imgs.clear();
        imgs.push(pe);
    }
    if std::env::var("SOTTR_AOT_ONLY").map(|v| v != "0").unwrap_or(true) {
        eng.precompile_all_and_lock();
    } else {
        eprintln!("[aot] WARNING SOTTR_AOT_ONLY=0: lazy compile fallback enabled (debug only, not a normal build path)");
    }
    0
}

#[no_mangle]
pub unsafe extern "C" fn w64_jit_add_image(
    image_base: u64,
    image_bytes: *const u8,
    image_size: usize,
    runtime_entry: u64,
) -> i32 {
    if image_bytes.is_null() || image_size == 0 {
        return -1;
    }
    let eng = engine();
    let mut pe = MappedPe::from_memory(image_base, image_bytes, image_size);
    pe.runtime_entry_va = runtime_entry;
    // cacheable stays false: see compile_target (exe-keyed cache file).
    let targets: Vec<u64> = if eng.aot_locked.load(Ordering::Acquire) {
        pe.harvest_targets()
    } else {
        Vec::new()
    };
    eng.images.write().unwrap().push(pe);
    if eng.aot_locked.load(Ordering::Acquire) {
        // Load-time AOT for a newly mapped guest DLL: compile its
        // harvested targets now, before any of its code runs; the lock
        // is never dropped. (No guest DLL maps today: modules_lazy.c
        // lists only the exe and LoadLibrary returns host modules.)
        let total = targets.len();
        let (ok, fail) = eng.compile_targets(&targets);
        eprintln!("[aot] add_image base=0x{image_base:x} precompiled ok={ok} fail={fail} total={total} locked=1");
    }
    0
}

#[no_mangle]
pub unsafe extern "C" fn w64_jit_call(c: *mut SeCpu, mut target: u64) -> i32 {
    if c.is_null() {
        return SE_TARGET;
    }
    let eng = engine();
    loop {
        let Some((func, has_eh)) = eng.nt_fast_lookup(target) else {
            if let Some(disp) = (*c).dispatch {
                return disp(c, target);
            }
            (*c).rip = target;
            (*c).error = SE_TARGET;
            return SE_TARGET;
        };
        let rc = memory::invoke_jit(c, target, func, has_eh);
        if rc == SE_TAIL_PENDING && (*c).error == SE_OK {
            target = (*c).rip;
            continue;
        }
        return rc;
    }
}

/// Direct continuation entry (skips EH push since caller's landing pad is already active).
#[no_mangle]
pub unsafe extern "C" fn w64_jit_call_raw(c: *mut SeCpu, mut target: u64) -> i32 {
    if c.is_null() {
        return SE_TARGET;
    }
    let eng = engine();
    let Some((func, _)) = eng.nt_fast_lookup(target) else {
        (*c).rip = target;
        (*c).error = SE_TARGET;
        return SE_TARGET;
    };
    let mut rc = func(c);
    while rc == SE_TAIL_PENDING && (*c).error == SE_OK {
        target = (*c).rip;
        let Some((f2, eh2)) = eng.nt_fast_lookup(target) else {
            if let Some(disp) = (*c).dispatch {
                return disp(c, target);
            }
            (*c).rip = target;
            (*c).error = SE_TARGET;
            return SE_TARGET;
        };
        rc = memory::invoke_jit(c, target, f2, eh2);
    }
    rc
}

#[no_mangle]
pub extern "C" fn w64_jit_stats(compiled_out: *mut u64, cached_out: *mut u64) {
    let eng = engine();
    if !compiled_out.is_null() {
        unsafe { *compiled_out = eng.compiled_count.load(Ordering::Relaxed); }
    }
    if !cached_out.is_null() {
        unsafe { *cached_out = eng.cache_loaded_count.load(Ordering::Relaxed); }
    }
}

/// True if `target` already has compiled AOT code. Lets C dispatch()
/// fail a locked miss loudly instead of re-entering w64_jit_dispatch,
/// which would recurse dispatch->jit->dispatch to stack overflow.
#[no_mangle]
pub extern "C" fn w64_jit_has_target(target: u64) -> i32 {
    match ENGINE.get() {
        Some(eng) => eng.nt_table.get_tagged(target).is_some() as i32,
        None => 0,
    }
}

#[no_mangle]
pub extern "C" fn w64_jit_aot_locked() -> i32 {
    match ENGINE.get() {
        Some(eng) => eng.aot_locked.load(Ordering::Acquire) as i32,
        None => 0,
    }
}

/// Boot-overlay progress: targets done/total in the current precompile
/// batch (cache hits count as done), plus the lock state.
#[no_mangle]
pub extern "C" fn w64_jit_aot_progress(done_out: *mut u64, total_out: *mut u64) -> i32 {
    match ENGINE.get() {
        Some(eng) => {
            if !done_out.is_null() {
                unsafe { *done_out = eng.aot_done.load(Ordering::Relaxed); }
            }
            if !total_out.is_null() {
                unsafe { *total_out = eng.aot_total.load(Ordering::Relaxed); }
            }
            eng.aot_locked.load(Ordering::Acquire) as i32
        }
        None => 0,
    }
}
