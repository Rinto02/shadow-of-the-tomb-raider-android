cmake_minimum_required(VERSION 3.22)
project(sottrrecomp C CXX)
set(ROOT ${CMAKE_CURRENT_SOURCE_DIR}/../..)
option(W64_LAZY_JIT "Clean-room on-device Cranelift ARM64 JIT (zero lifted game code)" ON)
set(DXVK32_SOURCE "${ROOT}/third_party/dxvk-3.2.1" CACHE PATH "Pinned DXVK 3.2.1 (tools/fetch_deps.sh)")
set(DXVK_SOURCE "${ROOT}/build/dxvk-src" CACHE PATH "DXVK 1.9 prepared by gfx/dxvk/prepare.py + shaders.py")
set(DXVK_LIBS "${ROOT}/build/dxvk-modern/lib" CACHE PATH "DXVK 3.2.1 shared libraries (tools/build_dxvk_android.sh)")
set(SOTTR_JIT_LIB "${ROOT}/jit/target/aarch64-linux-android/release/libsottrjit.a" CACHE FILEPATH "Cranelift ARM64 static library for Lazy JIT")

# Ensure every shared library (SDL3, libmain, libmain19, adrenotools hooks) is 16-KiB ELF page aligned for Android 15+.
add_link_options("-Wl,-z,max-page-size=16384")

set(SDL_SHARED ON CACHE BOOL "" FORCE)
set(SDL_STATIC OFF CACHE BOOL "" FORCE)
set(SDL_TEST_LIBRARY OFF CACHE BOOL "" FORCE)
set(SDL_TESTS OFF CACHE BOOL "" FORCE)
set(SDL_EXAMPLES OFF CACHE BOOL "" FORCE)
add_subdirectory(${ROOT}/third_party/SDL3-3.2.12 sdl3)

# Modern DXVK 3.2.1: upstream shared libraries, DT_NEEDED from
# libmain so the Android linker loads them from the APK exactly
# like libSDL3 (no dlopen path hunting, extractNativeLibs=false).
# hp_d3d11.cpp calls D3D11CreateDevice / CreateDXGIFactory1
# directly, so --as-needed cannot drop either DT_NEEDED.
foreach(_dxvk dxgi d3d11)
  if(NOT EXISTS "${DXVK_LIBS}/libdxvk_${_dxvk}.so")
    message(FATAL_ERROR "missing ${DXVK_LIBS}/libdxvk_${_dxvk}.so - run tools/build_dxvk_android.sh first")
  endif()
  add_library(dxvk_${_dxvk} SHARED IMPORTED)
  set_target_properties(dxvk_${_dxvk} PROPERTIES IMPORTED_LOCATION "${DXVK_LIBS}/libdxvk_${_dxvk}.so")
endforeach()

# DXVK native 1.9 (static), for libmain19. Its CMakeLists already
# carries hp_wsi.cpp and zerofg_presenter.cpp.
add_subdirectory(${ROOT}/gfx/dxvk dxvk)

# ZeroFG frame generation (Apache-2.0, fetched by tools/fetch_deps.sh into
# third_party/ZeroFG, never committed). Presenter hook:
# gfx/dxvk/zerofg_presenter.cpp, compiled into BOTH backends: 1.9 gets
# it through hp_dxvk above, the modern backend adds the same file to
# libmain below and routes DXVK 3.2.1's loader through its
# vkGetInstanceProcAddr wrapper (zerofg-gipa=1).
set(SOTTR_ZEROFG OFF)
if(EXISTS ${ROOT}/third_party/ZeroFG/CMakeLists.txt)
  set(SOTTR_ZEROFG ON)
  set(ZEROFG_PREBUILT_SHADERS ON CACHE STRING "" FORCE)
  set(ZEROFG_VULKAN_HEADERS_DIR "${ROOT}/third_party/Vulkan-Headers/include" CACHE PATH "" FORCE)
  add_subdirectory(${ROOT}/third_party/ZeroFG zerofg)
  target_link_libraries(hp_dxvk PUBLIC zerofg::zerofg)
  # DXVK 1.9's bundled Vulkan headers predate 1.3 (no VkPhysicalDeviceVulkan13Features /
  # VkFormatFeatureFlags2, which ZeroFG needs); fetched 1.3 headers first.
  target_include_directories(hp_dxvk BEFORE PRIVATE "${ROOT}/third_party/Vulkan-Headers/include")
  target_compile_features(hp_dxvk PRIVATE cxx_std_20)
endif()

set(ADRENO_DIR "")
if(EXISTS ${ROOT}/third_party/libadrenotools/CMakeLists.txt)
  set(ADRENO_DIR ${ROOT}/third_party/libadrenotools)
  add_subdirectory(${ADRENO_DIR} adrenotools)
endif()

# dual-dxvk-v2 preflight: tiny standalone probe (no SDL/DXVK/game,
# Vulkan headers only, every entry point via the imported driver's
# vkGetInstanceProcAddr) loaded before either game library so Java can
# still pick the backend. Always built and packaged; without
# libadrenotools it falls back to a direct dlopen of the driver.
# Headers: the pinned DXVK 3.2.1 submodule copy first, because that
# is the exact header set DXVK itself builds against; the fetched
# Vulkan-Headers v1.3.280 / NDK copies may predate some of the
# maintenance5/6 feature structs checked here.
add_library(vkpreflight SHARED ${CMAKE_CURRENT_SOURCE_DIR}/vk_preflight.cpp)
if(EXISTS "${DXVK32_SOURCE}/include/vulkan/include/vulkan/vulkan.h")
  target_include_directories(vkpreflight BEFORE PRIVATE "${DXVK32_SOURCE}/include/vulkan/include")
elseif(EXISTS "${ROOT}/third_party/Vulkan-Headers/include/vulkan/vulkan.h")
  target_include_directories(vkpreflight BEFORE PRIVATE "${ROOT}/third_party/Vulkan-Headers/include")
endif()
if(ADRENO_DIR)
  target_compile_definitions(vkpreflight PRIVATE SOTTR_ADRENOTOOLS=1)
  target_link_libraries(vkpreflight PRIVATE adrenotools)
  target_link_options(vkpreflight PRIVATE "-Wl,--exclude-libs,libadrenotools.a:liblinkernsbypass.a")
endif()
target_compile_options(vkpreflight PRIVATE -O2 -std=c++17 -Wall -Wextra)
target_link_libraries(vkpreflight PRIVATE log dl)

file(GLOB RT_SOURCES CONFIGURE_DEPENDS ${ROOT}/runtime/src/*.c)

# dual-dxvk-v1: the same game code twice. libmain links DXVK 3.2.1 shared
# libraries; libmain19 links DXVK 1.9 statically (hp_wsi.cpp is its window
# layer). Only one is ever loaded into the :game process.
function(sottr_game_library name)
  add_library(${name} SHARED ${CMAKE_CURRENT_SOURCE_DIR}/android_main.c ${CMAKE_CURRENT_SOURCE_DIR}/vk_driver.cpp
      ${RT_SOURCES} ${ROOT}/runtime/include/eh64.c ${ROOT}/gfx/hp_d3d11.cpp ${ARGN})
  target_include_directories(${name} PRIVATE ${ROOT}/runtime/include ${ROOT}/runtime/src ${ROOT}/third_party/stb)
  if(W64_LAZY_JIT)
    target_compile_definitions(${name} PRIVATE W64_LAZY_JIT=1)
  endif()
  if(ADRENO_DIR)
    target_compile_definitions(${name} PRIVATE SOTTR_ADRENOTOOLS=1)
    target_link_libraries(${name} PRIVATE adrenotools)
    target_link_options(${name} PRIVATE "-Wl,--exclude-libs,libadrenotools.a:liblinkernsbypass.a")
  endif()
  target_compile_options(${name} PRIVATE $<$<COMPILE_LANGUAGE:C>:-O2 -g -fwrapv -fno-strict-aliasing -ffp-contract=off -fsigned-char -Wno-unused-function>
      $<$<COMPILE_LANGUAGE:CXX>:-O2 -std=c++17 -w>)
  target_link_libraries(${name} PRIVATE SDL3::SDL3-shared vulkan log android m)
  if(W64_LAZY_JIT)
    target_link_libraries(${name} PRIVATE "${SOTTR_JIT_LIB}" dl)
  endif()
  set_target_properties(${name} PROPERTIES LINKER_LANGUAGE CXX)
endfunction()

sottr_game_library(main ${ROOT}/gfx/dxvk_modern/hp_platform.cpp
    ${ROOT}/gfx/dxvk/zerofg_presenter.cpp)
target_include_directories(main PRIVATE ${ROOT}/gfx/dxvk_modern
    ${DXVK32_SOURCE}/include ${DXVK32_SOURCE}/include/native
    ${DXVK32_SOURCE}/include/native/windows ${DXVK32_SOURCE}/include/native/directx)
target_compile_definitions(main PRIVATE NOMINMAX VK_USE_PLATFORM_ANDROID_KHR)
target_link_libraries(main PRIVATE dxvk_d3d11 dxvk_dxgi)
if(SOTTR_ZEROFG)
  target_link_libraries(main PRIVATE zerofg::zerofg)
  # Same rule as hp_dxvk: the fetched Vulkan 1.3 headers before any
  # DXVK/NDK copy, because ZeroFG needs the 1.3 types.
  target_include_directories(main BEFORE PRIVATE "${ROOT}/third_party/Vulkan-Headers/include")
endif()
# ZeroFG is C++20; the rest of libmain stays C++17 (sottr_game_library).
# Source properties are directory-scoped, so this does not touch the
# copy of the same file inside hp_dxvk (gfx/dxvk, already cxx_std_20).
# A source COMPILE_OPTIONS entry lands after the target options, so
# -std=c++20 wins over the target's -std=c++17 for this file only.
set_source_files_properties(${ROOT}/gfx/dxvk/zerofg_presenter.cpp
    PROPERTIES COMPILE_OPTIONS "-std=c++20")

sottr_game_library(main19)
target_compile_definitions(main19 PRIVATE SOTTR_DXVK19=1)
target_link_libraries(main19 PRIVATE hp_dxvk)
