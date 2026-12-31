#!/usr/bin/env bash
# Rebuilds the realtime voice engine (libllama_rt_server.so) and its Hexagon NPU libraries.
# Needs Docker, about 12 GB of disk, and a folder to work in: scripts/build-llama-rt.sh /tmp/llama-rt
set -euo pipefail
WS=$(mkdir -p "$1" && cd "$1" && pwd); OUT=$(cd "$(dirname "$0")/../app/src/main/jniLibs/arm64-v8a" && pwd)
COMMIT=6ea86e8 # llama.cpp b13876
IMAGE=ghcr.io/snapdragon-toolchain/arm64-android@sha256:e39e5e9c0957550a92c0de756b7556d81196c7c7f7328ed80de252bfb4878adf
[ -d "$WS/src" ] || git clone https://github.com/ggml-org/llama.cpp.git "$WS/src"
git -C "$WS/src" checkout -q --force "$COMMIT"
# NVIDIA's Dory2 support (llama.cpp PR 32766) plus a square delta net, the only shape the NPU can run.
git -C "$WS/src" apply "$(cd "$(dirname "$0")" && pwd)/llama-rt/dory2-npu.patch"
docker run --rm -v "$WS:/ws" --platform linux/amd64 "$IMAGE" bash -euc '
F="-march=armv8.2a+fp16+dotprod+i8mm -fvectorize -ffp-model=fast -fno-finite-math-only -flto -D_GNU_SOURCE"
cmake -S /ws/src -B /ws/android -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-31 -DANDROID_STL=c++_static -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
  "-DCMAKE_C_FLAGS=$F" "-DCMAKE_CXX_FLAGS=$F" "-DCMAKE_C_FLAGS_RELEASE=-O3 -DNDEBUG" "-DCMAKE_CXX_FLAGS_RELEASE=-O3 -DNDEBUG" \
  -DHEXAGON_SDK_ROOT=$HEXAGON_SDK_ROOT -DHEXAGON_TOOLS_ROOT=$HEXAGON_TOOLS_ROOT -DPREBUILT_LIB_DIR=android_aarch64 -DGGML_HEXAGON=ON \
  -DGGML_OPENCL=OFF -DGGML_OPENMP=OFF -DGGML_LLAMAFILE=OFF -DBUILD_SHARED_LIBS=OFF \
  -DLLAMA_OPENSSL=OFF -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_UI=OFF -DLLAMA_USE_PREBUILT_UI=OFF
ninja -C /ws/android llama-server htp-v73 htp-v75 htp-v79 htp-v81
$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip -s -o /ws/libllama_rt_server.so /ws/android/bin/llama-server'
cp "$WS/libllama_rt_server.so" "$WS"/android/ggml/src/ggml-hexagon/libggml-htp-v{73,75,79,81}.so "$OUT/"
