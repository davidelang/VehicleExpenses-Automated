<!-- GitHub PR body for pr-calib-safe-uint8-dequant → base: pr-x86-android-mobile-gap (#10714) -->
<!-- Demo: https://github.com/PaddlePaddle/Paddle-Lite/pull/8688 -->
### PR devices
Arm, x86

### PR types
Bug fixes, New features, Performance optimization

### PR changes
Kernels

### Description

Safe `int8`/`uint8` input dequantization and `fp32 -> uint8` output quantization `calib` kernels for ARM and x86 so greyscale camera pipelines can bind raw `uint8` inputs without host xor-128 copies or buffer-overread SEGVs, and emit `uint8` probability/heatmap outputs directly.

**Depends on:** PR1 (#10712) + PR2 (#10713).

**1. ARM safe dequant & output quant**
- **`lite/backends/arm/math/type_trans.{h,cc}` & `fp16/type_trans_fp16.{h,cc}`:**
  - Fix ARM `int8_to_fp32` software-pipelined NEON loads that read past `numel` on exact-sized external buffers (`ShareExternalMemory`) causing intermittent SEGVs.
  - Add `uint8_to_fp32`, `uint8_to_fp16`, and `int8_to_fp16` matching the signed xor-128 contract (`out = (u - 128) * scale`).
- **`lite/kernels/arm/calib_compute.{h,cc}`:**
  - Register `uint8_to_fp32`, `uint8_to_fp16`, `int8_to_fp16`, and `fp32_to_uint8` (clamped `[0, 1] -> [0, 255]`) on `calib` and `calib_once`.

**2. x86 matching calib kernels**
- **`lite/backends/x86/math/calib.{h,cc}`:** Add `uint8_to_fp32` scalar helper without speculative overread.
- **`lite/kernels/x86/calib_compute.{h,cc}`:** Register `uint8_to_fp32`, `int8_to_fp16`, `uint8_to_fp16`, and `fp32_to_uint8` on `calib` and `calib_once`.

**Local verification**
- Verified `arm64-v8a`, `armeabi-v7a`, and `x86_64` Android builds contain the expected calib kernel registrations and pass multi-ABI smoke + OCR functional tests under QEMU.
- Commit message includes `test=develop`.

**Stack**
- **PR3** of 4: cleanup (#10712) → Android x86 mobile-gap (#10713) → **this PR (#10714)** → opt analytic input/output quant & deterministic `.nb`.
