#!/bin/sh
# Build libmain.so (DXVK 3.2.1) + libmain19.so (DXVK 1.9) +
# libvkpreflight.so (dual-dxvk-v2 driver probe) + libdxvk_*.so +
# libSDL3.so + libadrenotools hooks (+ bundled Mesa Turnip) for arm64-v8a.
# dual-dxvk-v1: tools/build_dxvk_android.sh must have staged
# build/dxvk-modern/lib first (CMake fails loudly if it has not).
# env: ANDROID_SDK (default /sdk), JOBS (default 14)
set -e
ROOT=$(cd "$(dirname "$0")/.." && pwd)
SDK=${ANDROID_SDK:-/sdk}
NDK=$SDK/ndk/27.3.13750724
CMAKE=$SDK/cmake/3.31.6/bin/cmake
NINJA=$SDK/cmake/3.31.6/bin/ninja
BD=$ROOT/build/android-lazy
mkdir -p "$BD"
# ccache: unchanged C/C++ (DXVK/SDL/runtime) becomes cache hits even if
# Ninja decides to re-run a compile; changed files compile for real.
export CCACHE_DIR="${CCACHE_DIR:-$ROOT/.ci-cache/ccache}"
mkdir -p "$CCACHE_DIR"
LAUNCHER=""
if command -v ccache >/dev/null 2>&1; then
  LAUNCHER="-DCMAKE_C_COMPILER_LAUNCHER=ccache -DCMAKE_CXX_COMPILER_LAUNCHER=ccache"
fi
# shellcheck disable=SC2086
$CMAKE -S "$ROOT/android/native" -B "$BD" -G Ninja -DCMAKE_MAKE_PROGRAM="$NINJA" $LAUNCHER \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 \
  -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release -DW64_LAZY_JIT=ON > "$BD.cmake.log" 2>&1 || { tail -40 "$BD.cmake.log"; exit 1; }
if [ $# -gt 0 ]; then "$NINJA" -C "$BD" -j"${JOBS:-14}" "$@"; exit $?; fi
"$NINJA" -C "$BD" -j"${JOBS:-14}" main main19 vkpreflight
J="$ROOT/android/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$J"
S="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
# dual-dxvk-v2 preflight probe, loaded before either game library.
# Missing = hard failure, never an APK that cannot choose a backend.
test -f "$BD/libvkpreflight.so"
"$S" --strip-unneeded -o "$J/libvkpreflight.so" "$BD/libvkpreflight.so"
"$S" --strip-unneeded -o "$J/libmain.so" "$BD/libmain.so"
"$S" --strip-unneeded -o "$J/libmain19.so" "$BD/libmain19.so"
"$S" --strip-unneeded -o "$J/libSDL3.so" "$(find "$BD" -name libSDL3.so | head -1)"
if [ -d "$BD/adrenotools" ]; then
  "$NINJA" -C "$BD" -j"${JOBS:-14}" main_hook file_redirect_hook gsl_alloc_hook hook_impl
  for h in libmain_hook.so libfile_redirect_hook.so libgsl_alloc_hook.so libhook_impl.so; do
    SRC=$(find "$BD/adrenotools" -name "$h" | head -n1)
    [ -n "$SRC" ] && "$S" --strip-unneeded -o "$J/$h" "$SRC"
  done
fi
# Modern DXVK 3.2.1 shared libraries (DT_NEEDED from libmain; d3d10core
# ships alongside, as upstream builds it). Missing = hard failure, never
# an APK whose libmain cannot load.
for h in libdxvk_dxgi.so libdxvk_d3d11.so libdxvk_d3d10core.so; do
  test -f "$ROOT/build/dxvk-modern/lib/$h"
  "$S" --strip-unneeded -o "$J/$h" "$ROOT/build/dxvk-modern/lib/$h"
done
if [ -f "$ROOT/third_party/turnip/libvulkan_turnip.so" ]; then
  cp "$ROOT/third_party/turnip/libvulkan_turnip.so" "$J/libvulkan_turnip.so"
fi
ls -lh "$J"
