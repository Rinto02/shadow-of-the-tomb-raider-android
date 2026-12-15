#!/bin/sh
# Linux x86-64 Lazy JIT host build for Shadow of the Tomb Raider.
# Host is DXVK-Native 1.9 only (build/dxvk-host/libhp_dxvk.a), so it
# compiles as the dual-dxvk-v1 1.9 backend: -DSOTTR_DXVK19=1 in both
# the runtime and hp_d3d11 flags. The modern 3.2.1 backend is
# Android-only (tools/build_dxvk_android.sh).
set -e
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"

if [ ! -f jit/target/x86_64-unknown-linux-gnu/release/libsottrjit.a ] || [ -n "$FORCE_JIT" ]; then
  echo "== building Rust Cranelift JIT (x86_64-unknown-linux-gnu)"
  (cd jit && cargo build --release --target x86_64-unknown-linux-gnu)
fi

if [ ! -f build/dxvk-host/libhp_dxvk.a ]; then
  echo "== building DXVK Native (host)"
  sh tools/build_dxvk.sh host
fi

mkdir -p build/host-lazy/rt
RT="-O1 -g -DW64_LAZY_JIT=1 -DSOTTR_DXVK19=1 -Wall -Wno-unused-function -Wno-unused-variable -fwrapv -fno-strict-aliasing -ffp-contract=off -Iruntime/include -Iruntime/src -Ithird_party/stb"
for f in runtime/src/*.c runtime/include/eh64.c host/main.c; do
  o=build/host-lazy/rt/$(basename "$f" .c).o
  if [ ! -f "$o" ] || [ "$f" -nt "$o" ] || [ runtime/src/w64.h -nt "$o" ] || [ runtime/include/cpu64.h -nt "$o" ] || [ tools/build_host_lazy.sh -nt "$o" ]; then
    clang $RT -c "$f" -o "$o"
  fi
done

D=build/dxvk-src
DX="-DSOTTR_DXVK19=1 -DDXVK_NATIVE -DDXVK_PLATFORM_LINUX -DNOMINMAX -I$D -I$D/include -I$D/src/util -I$D/include/native -I$D/include/native/windows -I$D/include/native/directx -I$D/generated"
o=build/host-lazy/rt/hp_d3d11.o
if [ ! -f "$o" ] || [ gfx/hp_d3d11.cpp -nt "$o" ] || [ tools/build_host_lazy.sh -nt "$o" ]; then
  clang++ -std=c++17 -O1 -g -w $DX -c gfx/hp_d3d11.cpp -o "$o"
fi

clang++ -o build/host-lazy/sottr-lazy build/host-lazy/rt/*.o \
  jit/target/x86_64-unknown-linux-gnu/release/libsottrjit.a \
  build/dxvk-host/libhp_dxvk.a \
  -lvulkan -lX11 -lpthread -ldl -lm
ls -lh build/host-lazy/sottr-lazy
