<!-- GitHub PR body for pr-opt-analytic-quant → base: pr-calib-safe-uint8-dequant (NEW PR4) -->
<!-- Demo: https://github.com/PaddlePaddle/Paddle-Lite/pull/8688 -->
### PR devices
Arm, x86, Framework

### PR types
New features, Bug fixes

### PR changes
Opt, Optimizer, API, Model Parser

### Description

Adds `opt` graph passes and runtime configuration for analytic `int8`/`uint8` input normalization, optional output precision calibration (`fp16`/`uint8`), quantized weight loading, complete precision-name stringification for tailoring lists, and deterministic `.nb` header serialization.

**Depends on:** PR1 (#10712) + PR2 (#10713) + PR3 (#10714).

**1. Analytic input quant & output calib MIR passes**
- **`lite/core/optimizer/mir/analytic_input_quant_pass.{h,cc}`:** Inserts an input `calib` op (`int8` or `uint8`) using explicit `mean`/`std` parameters (folding normalization into the first quantized/float conv without calibration datasets).
- **`lite/core/optimizer/mir/output_calib_pass.{h,cc}`:** Inserts a trailing output `calib` op (`fp16` or `uint8`) before `fetch` so models such as text-detection heatmaps can emit compact `uint8` tensors directly.
- **`lite/core/optimizer/optimizer.cc`, `lite/api/paddle_use_passes.h`, `lite/api/cxx_api_impl.cc`:** Wire both passes into `Optimizer` / `CxxPredictor` when enabled.

**2. `opt` CLI & API/JNI config**
- **`lite/api/tools/{opt.cc,opt_base.h,opt_base.cc}`:** Add `--analytic_input_quant`, `--analytic_input_dtype`, `--analytic_input_mean`, `--analytic_input_std`, and `--output_calib_precision` flags.
- **`lite/api/{paddle_api.h,light_api.h,light_api.cc}` & `lite/api/android/jni/{native/convert_util_jni.h,src/com/baidu/paddle/lite/MobileConfig.java}`:** Expose config accessors for analytic input quant, output calib precision, and `keep_quantized_weights` in C++ and Java `MobileConfig`.

**3. Tailoring metadata & reproducible `.nb` output**
- **`lite/api/paddle_place.cc`:** Add `"kUInt8"` and `"kFP64"` entries to `PrecisionRepr()` after `"kInt16"` so `--record_tailoring_info=true` emits valid precision names instead of empty strings (`,kARM,,`) in `.tailored_kernels_list`.
- **`lite/model_parser/model_parser.cc`:** Zero-initialize the 16-byte `opt_version` header buffer in `SaveModelNaive` instead of copying uninitialized bytes past `version().c_str()`, making `.nb` output hashes deterministic when built outside a full git tree.

**Local verification**
- Host `opt` builds cleanly and passes `--help` / symbol gates (`analytic_input_mean`, `analytic_input_std`, `analytic_input_quant_pass`, `output_calib_pass`, `kUInt8`).
- Re-converting det/rec models produces valid `.tailored_kernels_list` and deterministic `.nb` sha256 hashes.
- Commit message includes `test=develop`.

**Stack**
- **PR4** of 4: cleanup (#10712) → Android x86 mobile-gap (#10713) → calib uint8/fp16/output-quant (#10714) → **this PR**.
