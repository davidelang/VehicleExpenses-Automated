<!-- GitHub PR body for pr-upstream-cleanup → base: develop (#10712) -->
<!-- Demo: https://github.com/PaddlePaddle/Paddle-Lite/pull/8688 -->
### PR devices
x86, Arm, Framework

### PR types
Bug fixes

### PR changes
Backends, API, Build system

### Description

Foundational build-system, toolchain, runtime safety, and kernel fixes for modern Android NDK (r23–r28 / clang 19), CMake 3.16+, and Linux builds. Upstream defaults are preserved everywhere.

**1. CMake & toolchain robustness**
- **`CMakeLists.txt`:** Raise `cmake_minimum_required` to `3.16` (CMake 4.x rejects `3.0`); add opt-in toggles with upstream-compatible defaults (`LITE_WITH_FAST_MATH=ON`, `LITE_WITH_LTO=ON`, `LITE_WITH_GC_SECTIONS=ON`, `LITE_WITH_BENCHMARK=ON`, `LITE_ANDROID_THIN_JNI=OFF`).
- **`cmake/configure.cmake`:** Guard x86 SIMD flags (`-msse3`/`-mavx`) to x86 targets only so ARM/AArch64 NDK r28+ clang builds do not fail with `unsupported option '-msse3'`.
- **`cmake/os/common.cmake`:** Allow empty `ARM_TARGET_OS` for desktop Linux host builds; respect `LITE_WITH_LTO=OFF` in tiny_publish builds.
- **`cmake/postproject.cmake`:**
  - Seed OpenMP variables directly on Android NDK clang (avoiding broken `FindOpenMP` probes on NDK r21–r28) while preserving `LITE_WITH_OHOS`.
  - Respect `LITE_WITH_FAST_MATH=OFF` (IEEE `-O2 -Os -ffp-contract=off -fno-fast-math`) and `LITE_WITH_GC_SECTIONS=OFF` (preserves static `KernelRegistrar` symbols when needed).
  - Do not append `+sve2` globally to `CMAKE_C/CXX_FLAGS` when `LITE_WITH_ARM8_SVE2=ON` (emitting SVE instructions into generic NEON TUs causes `SIGILL` on ARMv8.2 non-SVE2 devices such as Pixel 6).
- **`cmake/external/{mkldnn,gflags,glog}.cmake`:** Quote unquoted variables in `mkldnn.cmake`; propagate `CMAKE_C/CXX_FLAGS` into `gflags`/`glog` sub-builds.
- **`lite/CMakeLists.txt` & `lite/tools/copy_libs.cmake`:** Location-agnostic artifact packaging and gate `benchmark_bin` dependencies/copies on `LITE_WITH_BENCHMARK`.
- **`lite/kernels/CMakeLists.txt`:** In `LITE_BUILD_TAILOR`, copy `conv_depthwise_common.cc` (needed by ARM FP16 depthwise) and guard per-helper copies with `if(EXISTS ...)` so targets lacking optional conv helpers (e.g. x86) do not fail.
- **`lite/tools/build_android.sh` & `build_linux.sh`:** Map `armv8`/`armv7` to NDK ABI names (`arm64-v8a`/`armeabi-v7a`), handle modern Android SDK NDK directory names (`.../ndk/28.x`), pass `--with_fast_math`, `--with_lto`, `--with_gc_sections`, `--with_thin_jni`, `--with_benchmark`, and `ANDROID_STL`, and set `with_arm=OFF` on Linux x86.

**2. ARM64 & JNI runtime safety**
- **`lite/core/device_info.{h,cc}`:** Use `getauxval(AT_HWCAP)` (`HWCAP_ASIMDHP`/`HWCAP_ASIMDDP`) on Linux/Android ARM64 so newer/unknown SoCs do not fall back to disabling FP16/dotprod; add `EnsureCoreTopology()` and bounds checks before indexing core arrays.
- **`lite/backends/arm/math/CMakeLists.txt`, `lite/api/CMakeLists.txt`, `lite/kernels/arm/softmax_compute.cc`:** Build SVE2 math kernels with per-TU `-march=armv8.2-a+sve2+fp16+dotprod+i8mm+nolse` only (`math_arm_sve` / `PADDLELITE_OBJS` `sve/*.cc`), and fix missing `funcs_sve.h` include to `softmax_sve.h`.
- **`lite/core/op_registry.h`:** Mark static `KernelRegistrar` instances `__attribute__((used))` so clang does not dead-strip kernel registrations.
- **`lite/api/android/jni/native/paddle_lite_jni.cc`:** Catch C++ exceptions at JNI boundaries (`jni_try`) and rethrow as Java `RuntimeException` instead of aborting the process (`SIGABRT`) when `LITE_WITH_EXCEPTION=ON`.

**3. X86 & core fixes**
- **`lite/backends/x86/jit/more/intrinsic/crf_decoding.cc`:** Fix undeclared `alpha_value` and invalid `this` usage in AVX-512 CRF path.
- **`lite/backends/x86/math/im2col.cc` & `math_function.cc`:** Add missing explicit `signed char` instantiations for quantized x86 links.
- **`lite/backends/x86/math/elementwise_common_broadcast_config.h`:** Pass `__m128` by value in `_mm_relu_ps` for clang 19 compatibility.
- **`lite/kernels/x86/conv_direct.h`:** Implement `ReInitWhenNeeded()` to regenerate DirectConv JIT code when input/output spatial dimensions change across runs (e.g. variable-width OCR recognition).
- **`lite/core/dim.h`:** Stream operator for `DDimLite` compatible with both Android `replace_stl` and standard `std::ostream`.

**Local verification**
- Based on current `develop` (`8c07d68f8`).
- Commit message includes `test=develop`.

**Stack**
- **PR1** of 4: **cleanup** → Android x86 mobile-gap (#10713) → calib uint8/fp16/output-quant (#10714) → opt analytic input/output quant & deterministic `.nb`.
