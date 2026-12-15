#!/bin/sh
# Cross-build modern DXVK v3.2.1 (pinned 83247ae) for Android
# ARM64 and stage its shared libraries into build/dxvk-modern/lib.
#
# Adapted from the ROTTR dual-dxvk-v1 script (same runtime family;
# ROTTR device evidence is cited as ROTTR below -- none of it is
# SOTTR device proof, and this backend is SOTTR-unproven until a
# device log says otherwise). Patches, each anchored and failing
# loudly if upstream text moves:
#   - host callback table in src/util (window lifecycle, present
#     state, guest waitable handles, QPC, runtime log)
#   - Android WSI with the proven 1.9 lifecycle semantics
#   - custom-driver vkGetInstanceProcAddr hook (upstream loader
#     only tries libvulkan.so)
#   - logger -> runtime Download log
#   - VK_SUBOPTIMAL_KHR treated as success (Android identity
#     pre-transform presents SUBOPTIMAL every frame; 3.2.1 would
#     otherwise recreate the swapchain every frame)
#   - surface-generation recreation after pause/resume
#   - Win32 semaphore/event stubs -> guest handles (frame-latency
#     waitable object, Flush1, fence events)
#   - GetFrameStatistics SyncQPCTime on the guest 10 MHz QPC clock
#   - no versioned sonames (Android APK libraries), 16-KiB pages
#   - dxvk-modern-v6: VK_EXT_load_store_op_none accepted when the
#     KHR name is absent, and the singleton retries after a
#     throwing construction instead of returning null forever
# Deliberately NOT ported from the SOTTR 1.9 patch set
# (gfx/dxvk/prepare.py): the GPU profiler, TBDR render-pass
# patches and async pipeline compile (3.2.1 has upstream compiler
# workers); libmain19 keeps all of them. ZeroFG is NOT in here:
# libmain registers its vkGetInstanceProcAddr wrapper through the
# loader hook below (zerofg-gipa=1), exactly as 1.9 routes through
# sottr_zerofg_gipa().
#
# Usage: sh tools/build_dxvk_android.sh [dxvk_src] [ndk_dir]
# The fetched tree is reset to the pinned commit first, so a cached
# third_party can never carry stale patches into a build.
set -eu

SRC="${1:-third_party/dxvk-3.2.1}"
NDK="${2:-${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}}"
ROOT="$(pwd)"
API=29
DXVK_COMMIT="83247ae03db742faee609d31619a86dcdbfe0a3e"

if [ -z "$NDK" ] || [ ! -d "$NDK/toolchains/llvm" ]; then
    echo "Android NDK not found (pass as arg 2 or set ANDROID_NDK_HOME)" >&2
    exit 1
fi
test -f "$SRC/meson.build"
git config --global --add safe.directory '*' 2>/dev/null || true
ACTUAL="$(git -C "$SRC" rev-parse HEAD)"
if [ "$ACTUAL" != "$DXVK_COMMIT" ]; then
    echo "DXVK pin mismatch: expected $DXVK_COMMIT got $ACTUAL" >&2
    exit 1
fi
# Pristine pinned tree every build (cached third_party trap).
git -C "$SRC" checkout -q -- .
rm -rf "$SRC/src/wsi/android" "$SRC/build-android-arm64" \
       "$SRC/src/util/sottr_dxvk_host.h" "$SRC/src/util/sottr_dxvk_host.cpp"

# Meson is not in the builder image; a pip install inside the CI
# container is far cheaper than rebuilding the GHCR builder (NDK
# download) for one tool. Pinned; DXVK needs >=0.58, dxbc-spirv >=1.0.
if ! command -v meson >/dev/null 2>&1; then
    pip3 install --quiet --break-system-packages "meson==1.7.2" \
      || pip3 install --quiet "meson==1.7.2"
fi
meson --version

# --- Project sources copied into the fetched tree -------------------
mkdir -p "$SRC/src/wsi/android"
cp gfx/dxvk_modern/wsi_android.cpp "$SRC/src/wsi/android/"
cp gfx/dxvk_modern/sottr_dxvk_host.h gfx/dxvk_modern/sottr_dxvk_host.cpp \
   "$SRC/src/util/"

python3 - "$SRC" <<'PY'
import pathlib, sys
src = pathlib.Path(sys.argv[1])

def patch(rel, old, new, count=1):
    p = src / rel
    text = p.read_text()
    n = text.count(old)
    if n != count:
        raise SystemExit(
            f"DXVK patch anchor in {rel}: found {n}, expected {count}: {old[:80]!r}")
    p.write_text(text.replace(old, new))

# ---- Root meson: Android WSI define, NDK libc++, plain sonames ----
patch("meson.build",
      "  lib_sdl3 = dependency('sdl3', required: get_option('native_sdl3'))",
      "  if host_machine.system() == 'android'\n"
      "    compiler_args += ['-DDXVK_WSI_ANDROID']\n"
      "  endif\n"
      "  lib_sdl3 = dependency('sdl3', required: get_option('native_sdl3'))")
patch("meson.build",
      "  link_args += [\n"
      "    '-static-libgcc',\n"
      "    '-static-libstdc++',\n"
      "  ]",
      "  if host_machine.system() != 'android'\n"
      "    link_args += [\n"
      "      '-static-libgcc',\n"
      "      '-static-libstdc++',\n"
      "    ]\n"
      "  endif")
# Versioned sonames (libdxvk_dxgi.so.0) cannot live in an APK
# jniLibs directory and would break DT_NEEDED loading.
patch("meson.build",
      "  dxvk_so_version = {'version': dxvk_abi_version + '.' + dxvk_version[0] + dxvk_version[1] + dxvk_version[2]}",
      "  dxvk_so_version = host_machine.system() == 'android' ? {} : {'version': dxvk_abi_version + '.' + dxvk_version[0] + dxvk_version[1] + dxvk_version[2]}")

# ---- WSI + util sources ---------------------------------------------
patch("src/wsi/meson.build",
      "  'xcb/wsi_platform_xcb.cpp',\n]",
      "  'xcb/wsi_platform_xcb.cpp',\n"
      "  'android/wsi_android.cpp',\n]")
patch("src/wsi/meson.build",
      "wsi_lib = static_library('wsi', wsi_src,",
      "if host_machine.system() == 'android'\n"
      "  wsi_deps += [cpp.find_library('android'), cpp.find_library('log')]\n"
      "endif\n\n"
      "wsi_lib = static_library('wsi', wsi_src,")
patch("src/util/meson.build",
      "  'util_env.cpp',",
      "  'sottr_dxvk_host.cpp',\n  'util_env.cpp',")
patch("src/wsi/wsi_platform.h",
      "#if defined(DXVK_WSI_GLFW)\n  extern WsiBootstrap GlfwWSI;\n#endif",
      "#if defined(DXVK_WSI_GLFW)\n  extern WsiBootstrap GlfwWSI;\n#endif\n"
      "#if defined(DXVK_WSI_ANDROID)\n  extern WsiBootstrap AndroidWSI;\n#endif")
patch("src/wsi/wsi_platform.cpp",
      "#if defined(DXVK_WSI_GLFW)\n    &GlfwWSI,\n#endif",
      "#if defined(DXVK_WSI_GLFW)\n    &GlfwWSI,\n#endif\n"
      "#if defined(DXVK_WSI_ANDROID)\n    &AndroidWSI,\n#endif")
patch("src/wsi/wsi_platform.cpp",
      "#if defined(DXVK_WSI_WIN32)\n        hint = \"Win32\";",
      "#if defined(DXVK_WSI_ANDROID)\n        hint = \"Android\";\n"
      "#elif defined(DXVK_WSI_WIN32)\n        hint = \"Win32\";")
patch("src/wsi/wsi_window.h",
      "#if defined(DXVK_WSI_GLFW)\n    // Nothing to store\n#endif",
      "#if defined(DXVK_WSI_GLFW)\n    // Nothing to store\n#endif\n"
      "#if defined(DXVK_WSI_ANDROID)\n    // Nothing to store\n#endif")

# ---- Export the host wiring from both libraries ---------------------
for sym in ("src/dxgi/dxgi.sym", "src/d3d11/d3d11.sym"):
    patch(sym, "  local:",
          "    sottr_dxvk_register_host;\n"
          "    sottr_dxvk_set_instance_proc_addr;\n\n"
          "  local:")

# ---- Logger -> runtime Download log ---------------------------------
patch("src/util/log/log.cpp", '#include "log.h"\n',
      '#include "log.h"\n#include "../sottr_dxvk_host.h"\n')
patch("src/util/log/log.cpp", "          std::cerr << adjusted;\n",
      "          std::cerr << adjusted;\n"
      "          if (const SottrDxvkHost* hp = sottr_dxvk_host(); hp && hp->log_line)\n"
      "            hp->log_line(int(level), line.c_str());\n")

# ---- Custom-driver GIPA (adrenotools Turnip/custom) -----------------
patch("src/vulkan/vulkan_loader.cpp", '#include "../util/log/log.h"',
      '#include "../util/log/log.h"\n#include "../util/sottr_dxvk_host.h"')
patch("src/vulkan/vulkan_loader.cpp",
      "  static std::pair<HMODULE, PFN_vkGetInstanceProcAddr> loadVulkanLibrary() {\n",
      "  static std::pair<HMODULE, PFN_vkGetInstanceProcAddr> loadVulkanLibrary() {\n"
      "    // SOTTR: System/Turnip/custom selection is libmain's\n"
      "    // (vk_driver.cpp), and libmain may wrap the result in the\n"
      "    // ZeroFG presenter. A registered entry point is that\n"
      "    // driver/wrapper; unset means upstream libvulkan.so.\n"
      "    if (void* gipa = sottr_dxvk_instance_proc_addr()) {\n"
      "      Logger::info(\"Vulkan: Using host-registered vkGetInstanceProcAddr (driver+zerofg-gipa=1)\");\n"
      "      return std::make_pair(HMODULE(nullptr),\n"
      "        reinterpret_cast<PFN_vkGetInstanceProcAddr>(gipa));\n"
      "    }\n")

# ---- Game identity (not /system/bin/app_process64) ------------------
patch("src/util/util_env.cpp",
      "#elif defined(__linux__)\n    std::array<char, PATH_MAX> exePath = {};",
      "#elif defined(__linux__)\n"
      "    if (const char* hp = std::getenv(\"SOTTR_DXVK_EXE_PATH\"); hp && *hp)\n"
      "      return std::string(hp);\n"
      "    std::array<char, PATH_MAX> exePath = {};")

# ---- Win32 waitable objects as guest handles ------------------------
# Upstream native stubs return nullptr/FALSE: the frame-latency
# waitable object would be NULL (the game waits on it), Flush1 and
# fence events would never signal. Guest handles are small
# multiples of 4 (runtime core.c); anything else is left alone.
W = "src/util/util_win32_compat.h"
patch(W, '#include "log/log.h"',
      '#include "log/log.h"\n#include "sottr_dxvk_host.h"\n\n'
      'inline bool sottrGuestHandle(HANDLE h) {\n'
      '  uintptr_t v = reinterpret_cast<uintptr_t>(h);\n'
      '  return v >= 64 && v < 262144 && (v & 3) == 0;\n'
      '}')
patch(W, '  dxvk::Logger::warn("CreateSemaphoreA not implemented.");\n  return nullptr;',
      '  (void)lpSemaphoreAttributes; (void)lpName;\n'
      '  const SottrDxvkHost* hp = sottr_dxvk_host();\n'
      '  if (!hp || !hp->sem_create) return nullptr;\n'
      '  return hp->sem_create(lInitialCount > 0 ? uint32_t(lInitialCount) : 0u,\n'
      '                        lMaximumCount > 0 ? uint32_t(lMaximumCount) : 16u);')
patch(W, '  dxvk::Logger::warn("ReleaseSemaphore not implemented.");\n  return FALSE;',
      '  (void)lpPreviousCount;\n'
      '  const SottrDxvkHost* hp = sottr_dxvk_host();\n'
      '  if (!hp || !hp->sem_release || !sottrGuestHandle(hSemaphore)) return FALSE;\n'
      '  for (LONG i = 0; i < lReleaseCount; i++) hp->sem_release(hSemaphore);\n'
      '  return TRUE;')
patch(W, '  dxvk::Logger::warn("SetEvent not implemented.");\n  return FALSE;',
      '  const SottrDxvkHost* hp = sottr_dxvk_host();\n'
      '  if (!hp || !hp->event_set || !sottrGuestHandle(hEvent)) return FALSE;\n'
      '  hp->event_set(hEvent);\n'
      '  return TRUE;')
# Same guest handle, not a counted duplicate: the runtime handle
# table has no refcounts, and the proven 1.9 build also handed the
# game the swap chain's own waitable handle.
patch(W, '  dxvk::Logger::warn("DuplicateHandle not implemented.");\n  return FALSE;',
      '  (void)hSourceProcessHandle; (void)hTargetProcessHandle;\n'
      '  (void)dwDesiredAccess; (void)bInheritHandle; (void)dwOptions;\n'
      '  if (!lpTargetHandle || !sottrGuestHandle(hSourceHandle)) return FALSE;\n'
      '  *lpTargetHandle = hSourceHandle;\n'
      '  return TRUE;')
patch(W, '  dxvk::Logger::warn("CloseHandle not implemented.");\n  return FALSE;',
      '  const SottrDxvkHost* hp = sottr_dxvk_host();\n'
      '  if (!hp || !hp->handle_close || !sottrGuestHandle(hObject)) return FALSE;\n'
      '  hp->handle_close(hObject);\n'
      '  return TRUE;')
patch(W, '  dxvk::Logger::warn("GetCurrentProcess not implemented.");\n  return nullptr;',
      '  return reinterpret_cast<HANDLE>(intptr_t(-1));')

# ---- GetFrameStatistics on the guest QPC clock -----------------------
# 3.2.1 fills SyncQPCTime natively, but from CLOCK_MONOTONIC
# nanoseconds; the guest QueryPerformanceFrequency is 10 MHz, so
# the raw value reads 100x too fast. Refresh counts keep DXVK's
# internal clock; only the value handed to the game is replaced.
patch("src/dxgi/dxgi_swapchain.cpp", '#include "../util/util_misc.h"',
      '#include "../util/util_misc.h"\n#include "../util/sottr_dxvk_host.h"')
patch("src/dxgi/dxgi_swapchain.cpp",
      "    pStats->SyncQPCTime.QuadPart  = frameStatistics.PresentQPCTime;",
      "    pStats->SyncQPCTime.QuadPart  = frameStatistics.PresentQPCTime;\n"
      "    if (const SottrDxvkHost* hp = sottr_dxvk_host(); hp && hp->qpc)\n"
      "      pStats->SyncQPCTime.QuadPart = int64_t(hp->qpc());")

# ---- Presenter: SUBOPTIMAL + resume surface generation --------------
P = "src/dxvk/dxvk_presenter.cpp"
patch(P, '#include "../wsi/wsi_window.h"',
      '#include "../wsi/wsi_window.h"\n'
      '#include "../util/sottr_dxvk_host.h"\n\n'
      'namespace {\n'
      '// Android: identity pre-transform on a landscape surface\n'
      '// returns VK_SUBOPTIMAL_KHR from acquire and present every\n'
      '// frame (proven in the 1.9 port). It is a successful\n'
      '// acquire/present with a valid image; 3.2.1 treats any\n'
      '// non-SUCCESS as recreate-the-swapchain, i.e. every frame.\n'
      'VkResult sottrSuboptimalOk(VkResult r) {\n'
      '  return r == VK_SUBOPTIMAL_KHR ? VK_SUCCESS : r;\n'
      '}\n'
      '}  // namespace')
patch(P, "m_acquireStatus = m_vkd->vkAcquireNextImageKHR(",
      "m_acquireStatus = sottrSuboptimalOk(m_vkd->vkAcquireNextImageKHR(",
      count=3)
patch(P, "&m_imageIndex);", "&m_imageIndex));", count=3)
patch(P,
      "    VkResult status = m_vkd->vkQueuePresentKHR(\n"
      "      m_device->queues().graphics.queueHandle, &info);",
      "    VkResult status = sottrSuboptimalOk(m_vkd->vkQueuePresentKHR(\n"
      "      m_device->queues().graphics.queueHandle, &info));")
patch("src/dxvk/dxvk_presenter.h",
      "    bool                        m_dirtySwapchain = false;",
      "    uint64_t                    m_sottrSurfaceGen = 0;\n"
      "    bool                        m_dirtySwapchain = false;")
# Pause/resume: libmain bumps the generation on every ANativeWindow
# change. Adreno does not reliably return SURFACE_LOST for the old
# surface, so a changed generation forces surface+swapchain
# recreation through upstream's own dirty-surface path.
patch(P,
      "  void Presenter::updateSwapChain() {\n",
      "  void Presenter::updateSwapChain() {\n"
      "    if (m_surface) {\n"
      "      const SottrDxvkHost* hp = sottr_dxvk_host();\n"
      "      if (hp && hp->surface_gen && hp->surface_gen() != m_sottrSurfaceGen) {\n"
      "        Logger::warn(\"Presenter: ANativeWindow changed (resume), recreating surface\");\n"
      "        m_dirtySurface = true;\n"
      "      }\n"
      "    }\n\n")
patch(P,
      "  VkResult Presenter::checkSwapChainStatus() {\n"
      "    std::lock_guard lock(m_surfaceMutex);\n",
      "  VkResult Presenter::checkSwapChainStatus() {\n"
      "    std::lock_guard lock(m_surfaceMutex);\n\n"
      "    updateSwapChain();\n")
patch(P,
      "  VkResult Presenter::createSurface() {\n"
      "    VkResult vr = m_surfaceProc(&m_surface);\n",
      "  VkResult Presenter::createSurface() {\n"
      "    VkResult vr = m_surfaceProc(&m_surface);\n\n"
      "    if (vr == VK_SUCCESS) {\n"
      "      const SottrDxvkHost* hp = sottr_dxvk_host();\n"
      "      if (hp && hp->surface_gen)\n"
      "        m_sottrSurfaceGen = hp->surface_gen();\n"
      "    }\n")

# ---- One Vulkan device per adapter (dxvk-modern-v3) ----------------
# ROTTR CI #37 device evidence (SOTTR unproven): two explicit-adapter D3D11 devices were
# created successfully, then the game's no-output feature-level
# probe (null adapter, HARDWARE, no levels; S_FALSE on DXVK 1.9)
# failed in vkCreateDevice with VK_ERROR_FEATURE_NOT_PRESENT, and
# safe mode failed identically. The enabled extension/feature dump
# was byte-identical for success, failure and safe mode, and the
# null-adapter path in 3.2.1 already resolves through the same
# DXGI singleton instance and the same DxvkAdapter, so this is not
# adapter routing or a feature-level request: feature levels are
# only examined after createDevice(). The System Adreno driver
# rejects another logical device with this feature set while the
# earlier ones exist. Reuse one DxvkDevice per adapter for every
# D3D11 device/probe in the process instead of creating a new
# VkDevice each time. D3D11 devices, contexts and swap chains stay
# separate objects; DXVK contexts/submission are already the
# multi-context path. The adapter<->device Rc cycle deliberately
# keeps it for process life (one game process, no in-process
# restart); importDevice is untouched.
patch("src/dxvk/dxvk_adapter.h",
      '#include "../util/util_gdi.h"',
      '#include "../util/thread.h"\n#include "../util/util_gdi.h"')
patch("src/dxvk/dxvk_adapter.h",
      "    Rc<DxvkDevice> createDevice(bool safeMode);",
      "    dxvk::mutex             m_sottrDeviceMutex;\n"
      "    Rc<DxvkDevice>          m_sottrSharedDevice;\n"
      "    uint32_t                m_sottrDeviceCalls = 0;\n\n"
      "    Rc<DxvkDevice> createDevice(bool safeMode);")
patch("src/dxvk/dxvk_adapter.cpp",
      "  Rc<DxvkDevice> DxvkAdapter::createDevice() {\n"
      "    Rc<DxvkDevice> device = createDevice(false);\n\n"
      "    if (!device)\n"
      "      device = createDevice(true);\n\n"
      "    if (!device)\n"
      '      throw DxvkError("Failed to initialize DXVK device.");\n\n'
      "    return device;\n"
      "  }",
      "  Rc<DxvkDevice> DxvkAdapter::createDevice() {\n"
      "    std::lock_guard lock(m_sottrDeviceMutex);\n"
      "    uint32_t call = ++m_sottrDeviceCalls;\n\n"
      "    if (m_sottrSharedDevice) {\n"
      '      Logger::warn(str::format("dxvk-modern-v3 shared Vulkan device reused call=", call));\n'
      "      return m_sottrSharedDevice;\n"
      "    }\n\n"
      "    Rc<DxvkDevice> device = createDevice(false);\n\n"
      "    if (!device)\n"
      "      device = createDevice(true);\n\n"
      "    if (!device)\n"
      '      throw DxvkError("Failed to initialize DXVK device.");\n\n'
      "    m_sottrSharedDevice = device;\n"
      '    Logger::warn(str::format("dxvk-modern-v3 shared Vulkan device created call=", call));\n'
      "    return device;\n"
      "  }")

# ---- Qualcomm float controls (dxvk-modern-v4) -----------------------
# ROTTR CI #38 device evidence (SOTTR unproven): menu text visible, menu background and
# gameplay black, thousands of presents and full scene COM traffic,
# with the first pipeline failure only after its Syria load. The proven
# SOTTR 1.9 port already documented this driver family: Qualcomm
# proprietary fragment shaders with SignedZeroInfNanPreserve read
# gl_FragCoord as (0,0), collapsing fullscreen SV_Position post
# passes to one texel (gfx/dxvk/prepare.py). 3.2.1 removed
# d3d11.floatControls and copies the vk12 signed-zero properties
# with no Qualcomm exception; dxvk_shader_ir.cpp also gates
# floatControls2 on SupportsSzInfNanPreserve32. Clearing only the
# three signed-zero flags on Qualcomm proprietary therefore removes
# both the legacy execution mode and the floatControls2 path, while
# leaving Turnip, rounding and denorm modes untouched. DXVK's shader
# cache key includes the full shader options, so old entries are not
# reused. One diagnostic line records the raw properties and final
# flags; the four depth-only -13 pipelines are a separate item.
patch("src/dxvk/dxvk_device.cpp",
      "    if (m_features.khrShaderFloatControls2.shaderFloatControls2)\n"
      "      m_shaderOptions.spirv.set(DxvkShaderSpirvFlag::SupportsFloatControls2);\n",
      "    if (m_features.khrShaderFloatControls2.shaderFloatControls2)\n"
      "      m_shaderOptions.spirv.set(DxvkShaderSpirvFlag::SupportsFloatControls2);\n\n"
      "    {\n"
      "      bool sottrQualcomm = m_adapter->matchesDriver(VK_DRIVER_ID_QUALCOMM_PROPRIETARY);\n"
      "      if (sottrQualcomm)\n"
      "        m_shaderOptions.spirv.clr(DxvkShaderSpirvFlag::SupportsSzInfNanPreserve16,\n"
      "                                  DxvkShaderSpirvFlag::SupportsSzInfNanPreserve32,\n"
      "                                  DxvkShaderSpirvFlag::SupportsSzInfNanPreserve64);\n"
      '      Logger::warn(str::format("dxvk-modern-v4 float-controls=sz-off-qualcomm driverID=", uint32_t(m_properties.vk12.driverID),\n'
      '        " qualcomm=", sottrQualcomm ? 1 : 0,\n'
      '        " sz16=", m_properties.vk12.shaderSignedZeroInfNanPreserveFloat16,\n'
      '        " sz32=", m_properties.vk12.shaderSignedZeroInfNanPreserveFloat32,\n'
      '        " sz64=", m_properties.vk12.shaderSignedZeroInfNanPreserveFloat64,\n'
      '        " rte32=", m_properties.vk12.shaderRoundingModeRTEFloat32,\n'
      '        " denormFlush32=", m_properties.vk12.shaderDenormFlushToZeroFloat32,\n'
      '        " denormIndependence=", uint32_t(m_properties.vk12.denormBehaviorIndependence),\n'
      '        " fc2=", m_features.khrShaderFloatControls2.shaderFloatControls2,\n'
      '        " spirv=", m_shaderOptions.spirv.raw()));\n'
      "    }\n")

# ---- Opaque alpha on present (dxvk-modern-v5) ------------------------
# Ported from the 1.9 patch set (gfx/dxvk/prepare.py), missed in the
# 3.2.1 keep/drop review. The game's back buffer can carry alpha=0 on
# 3D pixels and 1 on 2D UI; if Android composites the SurfaceView with
# that alpha, the scene disappears while menu text stays visible (the
# ROTTR CI #38 symptom, not fixed by v4). The swapchain already asks for
# OPAQUE composite, so also write 1.0 from every present shader.
for name in ("frag", "frag_blit", "frag_ms", "frag_ms_blit"):
    patch("src/dxvk/shaders/dxvk_present_%s.frag" % name,
          "  o_color = sc_rgb_to_output(o_color);\n}",
          "  o_color = sc_rgb_to_output(o_color);\n  o_color.a = 1.0f;\n}")
# One line per swapchain, so the next log proves which format is shown.
patch(P,
      "    swapInfo.compositeAlpha         = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;\n",
      "    swapInfo.compositeAlpha         = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;\n"
      '    Logger::warn(str::format("dxvk-modern-v5 present-alpha=forced-1 swapchain-format=",\n'
      '      uint32_t(surfaceFormat.format), " colorspace=", uint32_t(surfaceFormat.colorSpace),\n'
      '      " extent=", imageExtent.width, "x", imageExtent.height));\n')

# ---- EXT load_store_op_none + singleton retry (dxvk-modern-v6) -----
# SOTTR CI #119 device evidence: an imported Turnip (Mesa 26.3.2)
# was rejected outright because 3.2.1 requires
# VK_KHR_load_store_op_none ("No adapters"), and the next
# CreateDXGIFactory then crashed on a null instance (below). A
# supported other driver runs modern DXVK; its glitch is a separate
# item and nothing here guesses at it.
# VK_EXT_load_store_op_none and the KHR promotion are the same
# extension: no feature struct or sType, identical
# VK_ATTACHMENT_LOAD_OP_NONE / STORE_OP_NONE values, and DXVK only
# tracks it as a VkBool32 set from the matched extension's
# specVersion (chainFeature in dxvk_device_info.h). So when the
# enumerated list has the EXT name but not KHR, rename both the
# supported and enabled entries to EXT before upstream's matching
# loop runs; matching, feature enablement and the enabled-extension
# list then all see the name the driver actually exposes. KHR is
# preferred and KHR drivers are untouched. Deliberately no Vulkan
# 1.4 apiVersion forcing: a driver with neither name still fails
# upstream's required-feature check, and the log line says so.
patch("src/dxvk/dxvk_device_info.cpp",
      "    // Use the supported spec version as a way to indicate extension support.\n"
      "    // We may ignore certain extensions if the spec version is too old.\n",
      "    {\n"
      "      // SOTTR dxvk-modern-v6: accept VK_EXT_load_store_op_none\n"
      "      // when the KHR name is absent (same extension, no feature\n"
      "      // struct, same enum values). KHR stays preferred.\n"
      "      auto sottrHasExtension = [&extensions] (const char* name) {\n"
      "        return std::any_of(extensions.begin(), extensions.end(),\n"
      "          [name] (const VkExtensionProperties& e) {\n"
      "            return !std::strcmp(e.extensionName, name);\n"
      "          });\n"
      "      };\n\n"
      "      bool sottrKhr = sottrHasExtension(VK_KHR_LOAD_STORE_OP_NONE_EXTENSION_NAME);\n"
      "      bool sottrExt = sottrHasExtension(VK_EXT_LOAD_STORE_OP_NONE_EXTENSION_NAME);\n\n"
      "      if (!sottrKhr && sottrExt) {\n"
      "        m_extensionsSupported.khrLoadStoreOpNone =\n"
      "          vk::makeExtension(VK_EXT_LOAD_STORE_OP_NONE_EXTENSION_NAME);\n"
      "        m_extensionsEnabled.khrLoadStoreOpNone =\n"
      "          vk::makeExtension(VK_EXT_LOAD_STORE_OP_NONE_EXTENSION_NAME);\n"
      "      }\n\n"
      '      Logger::warn(str::format("dxvk-modern-v6 load-store-op-none choice=",\n'
      '        sottrKhr ? "khr" : sottrExt ? "ext" : "none",\n'
      '        " khr=", sottrKhr ? 1 : 0,\n'
      '        " ext=", sottrExt ? 1 : 0,\n'
      '        " api=", VK_API_VERSION_MAJOR(m_properties.core.properties.apiVersion), ".",\n'
      "                 VK_API_VERSION_MINOR(m_properties.core.properties.apiVersion),\n"
      '        " maintenance5=", sottrHasExtension(VK_KHR_MAINTENANCE_5_EXTENSION_NAME) ? 1 : 0,\n'
      '        " maintenance6=", sottrHasExtension(VK_KHR_MAINTENANCE_6_EXTENSION_NAME) ? 1 : 0,\n'
      '        " swapchain=", sottrHasExtension(VK_KHR_SWAPCHAIN_EXTENSION_NAME) ? 1 : 0));\n'
      "    }\n\n"
      "    // Use the supported spec version as a way to indicate extension support.\n"
      "    // We may ignore certain extensions if the spec version is too old.\n")
# Same CI #119 log, second half: Singleton::acquire incremented
# m_useCount before constructing, so when DxvkInstance threw ("No
# adapters") the singleton stayed poisoned -- every later acquire
# skipped construction and returned null, and the second
# CreateDXGIFactory crashed dereferencing it at 0x28. Construct
# whenever there is no object and count only a successful acquire,
# so a retry really retries (and throws again, loudly, if the
# driver is still unsuitable) instead of handing out null.
patch("src/util/util_singleton.h",
      "    if (!(m_useCount++))\n"
      "      m_object = new T(constantArgs...);\n",
      "    if (!m_object)\n"
      "      m_object = new T(constantArgs...);\n"
      "    m_useCount++;\n")

print("DXVK 3.2.1 Android patches applied")
PY

# --- Meson cross file for NDK clang ---------------------------------
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
CROSS="$(mktemp /tmp/dxvk-android-cross.XXXXXX.txt)"
cat > "$CROSS" <<EOF
[binaries]
c = '$TOOLCHAIN/bin/aarch64-linux-android$API-clang'
cpp = '$TOOLCHAIN/bin/aarch64-linux-android$API-clang++'
ar = '$TOOLCHAIN/bin/llvm-ar'
strip = '$TOOLCHAIN/bin/llvm-strip'
pkgconfig = 'pkg-config'

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'

[built-in options]
c_link_args = ['-Wl,-z,max-page-size=16384']
cpp_args = ['-stdlib=libc++', '-Wno-unused-command-line-argument']
cpp_link_args = ['-stdlib=libc++', '-static-libstdc++', '-Wl,--no-undefined', '-Wl,-z,max-page-size=16384']
EOF

BUILD="$SRC/build-android-arm64"
# Release = -O3 in Meson. D3D10: the interfaces live in the d3d11
# library upstream; enable_d3d10 also builds d3d10core, shipped
# alongside. No D3D8/9, no SDL/GLFW/XCB/Wayland WSI.
meson setup "$BUILD" "$SRC" \
    --cross-file "$CROSS" \
    --buildtype release \
    -Denable_dxgi=true \
    -Denable_d3d11=true \
    -Denable_d3d10=true \
    -Denable_d3d8=false \
    -Denable_d3d9=false \
    -Dnative_sdl3=disabled \
    -Dnative_sdl2=disabled \
    -Dnative_glfw=disabled \
    -Dnative_xcb=disabled \
    -Dnative_wayland=disabled
ninja -C "$BUILD" -j"${JOBS:-$(nproc)}"

# --- Stage + verify --------------------------------------------------
DEST="$ROOT/build/dxvk-modern/lib"
mkdir -p "$DEST"
for lib in libdxvk_dxgi.so libdxvk_d3d11.so libdxvk_d3d10core.so; do
    path="$(find "$BUILD" -name "$lib" -type f | head -n 1)"
    if [ -z "$path" ]; then
        echo "DXVK build did not produce $lib" >&2
        find "$BUILD" -name '*.so*' >&2
        exit 1
    fi
    cp "$path" "$DEST/$lib"
    "$TOOLCHAIN/bin/llvm-readelf" -h "$DEST/$lib" | grep -q "AArch64"
    # Plain soname only: a versioned DT_NEEDED cannot load from an APK.
    if "$TOOLCHAIN/bin/llvm-readelf" -d "$DEST/$lib" | grep -E "NEEDED|SONAME" | grep -q "libdxvk_[a-z0-9]*\.so\."; then
        echo "versioned DXVK soname in $lib" >&2
        "$TOOLCHAIN/bin/llvm-readelf" -d "$DEST/$lib" >&2
        exit 1
    fi
    echo "staged $lib"
done
"$TOOLCHAIN/bin/llvm-nm" -D "$DEST/libdxvk_d3d11.so" | grep -q " D3D11CreateDevice$"
"$TOOLCHAIN/bin/llvm-nm" -D "$DEST/libdxvk_dxgi.so" | grep -q " CreateDXGIFactory1$"
for lib in libdxvk_dxgi.so libdxvk_d3d11.so; do
    "$TOOLCHAIN/bin/llvm-nm" -D "$DEST/$lib" | grep -q " sottr_dxvk_register_host$"
    "$TOOLCHAIN/bin/llvm-nm" -D "$DEST/$lib" | grep -q " sottr_dxvk_set_instance_proc_addr$"
    strings "$DEST/$lib" | grep -q "dxvk-modern-v1 DXVK 3.2.1"
    strings "$DEST/$lib" | grep -q "dxvk-modern-v6 load-store-op-none choice="
done
strings "$DEST/libdxvk_d3d11.so" | grep -q "dxvk-modern-v3 shared Vulkan device reused call="
strings "$DEST/libdxvk_dxgi.so" | grep -q "dxvk-modern-v3 shared Vulkan device created call="
strings "$DEST/libdxvk_d3d11.so" | grep -q "dxvk-modern-v4 float-controls=sz-off-qualcomm driverID="
strings "$DEST/libdxvk_d3d11.so" | grep -q "dxvk-modern-v5 present-alpha=forced-1 swapchain-format="
strings "$DEST/libdxvk_d3d11.so" | grep -q "zerofg-gipa=1"
ls -lh "$DEST"
echo "DXVK 3.2.1 Android ARM64 build OK (dual-dxvk-v1 modern backend, dxvk-modern-v1/v3/v4/v5/v6 in these libraries; COM ranges live in libmain)"
