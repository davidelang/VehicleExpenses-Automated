<!-- GitHub PR body for pr-x86-android-mobile-gap → base: pr-upstream-cleanup (#10713) -->
<!-- Demo: https://github.com/PaddlePaddle/Paddle-Lite/pull/8688 -->
### PR devices
x86, Arm

### PR types
New features, Bug fixes

### PR changes
Backends, API

### Description

Bridges the Android **x86 / x86_64** "mobile gap" so emulator ABIs build cleanly with `LITE_ON_TINY_PUBLISH=ON` and Android NDK clang (r20b through r28c), without affecting desktop Linux x86 or ARM Android.

**Depends on:** PR1 (`pr-upstream-cleanup`, #10712).

**1. CMake / NDK integration**
- **`CMakeLists.txt`, `cmake/os/android.cmake`, `cmake/postproject.cmake`, `cmake/external/openblas.cmake`:** Allow `LITE_ON_TINY_PUBLISH` with `(LITE_WITH_ARM OR LITE_WITH_X86)`; configure x86/x86_64 NDK triples, sysroot, and `libc++` using `${ANDROID_NDK}` / `${CMAKE_ANDROID_NDK}` everywhere (no hardcoded `/opt/android-ndk-r20b`).
- **`cmake/backends/common.cmake`, `cmake/cblas.cmake`, `cmake/simd.cmake`, `TryRunResults.cmake`:** Isolate x86 backend includes; propagate `CROSS_COMPILE_CMAKE_ARGS`; cross-compile-friendly AVX settings.
- **`cmake/external/openblas.cmake`:** Build OpenBLAS for Android x86/x86_64 with `DYNAMIC_ARCH=0 TARGET=CORE2 ONLY_CBLAS=1 USE_THREAD=1 NUM_THREADS=4` so multi-threaded emulator inference works while keeping static size small.
- **`lite/api/CMakeLists.txt`:** Re-apply x86 AVX2 compile flags for `PADDLELITE_OBJS`; link `atomic` on Android x86; add opt-in `LITE_ANDROID_THIN_JNI` so `libpaddle_lite_jni.so` can link against `libpaddle_light_api_shared.so` (avoiding duplicated `PADDLELITE_OBJS` / missing OpenBLAS+xxhash link errors).

**2. Source & runtime threading**
- **`lite/backends/x86/mklml.{h,cc}`:** Gate MKL headers/calls behind `LITE_WITH_MKL` so Android NDK OpenBLAS builds (`WITH_MKL=OFF`) do not `#include <mkl.h>`.
- **`lite/backends/x86/fluid/{data_type.h,selected_rows.{h,cc}}`, `port.h`, `lite/utils/log/logging.cc`:** Tiny-publish and Android logging compatibility without desktop Protobuf leakage.
- **`lite/api/{cxx_api_impl.cc,light_api_impl.cc}`:** When `x86_math_num_threads` is left at default (`<= 1`), fall back to `config.threads()` and apply `omp_set_num_threads` so `MobileConfig.setThreads(N)` drives x86 OpenBLAS/OpenMP threads on Android emulators.
- **`lite/api/tools/benchmark/{CMakeLists.txt,benchmark.h,benchmark.cc}`:** Enable Android x86 tiny-publish benchmark builds (with quoted `${ARM_TARGET_ARCH_ABI}` so host `opt` configure does not fail when unset).

**Local verification**
- Android `x86_64`, `arm64-v8a`, and `armeabi-v7a` JNI builds succeed on NDK r28c.
- Commit message includes `test=develop`.

**Stack**
- **PR2** of 4: cleanup (#10712) → **this PR (#10713)** → calib uint8/fp16/output-quant (#10714) → opt analytic input/output quant & deterministic `.nb`.
