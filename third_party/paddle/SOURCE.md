# paddle (Paddle-Lite) pin — VehicleExpenses

| | |
|--|--|
| **Fork** | `https://github.com/davidelang/Paddle-Lite.git` |
| **Pin SHA** | `3286394e5d8126795bfa1bd564aea34636673545` = tip of **`pr-arm-fp16-v5-v6-ops`** |
| **Stack** | Clean 4-PR stack (PR1 #10712, PR2 #10713, PR3 #10714, PR4 #10718; zero overlays/patches) |
| **build_time** | `few_hours` (Docker image once + per-ABI Android build) |
| **reproducible** | `false` (NDK, Docker base, third-party tarball, timestamps) |
| **Products** | `artifact/jni/{arm64-v8a,armeabi-v7a,x86_64}/libpaddle_*.so`, `PaddlePredictor.jar` |
| **Strip** | Host `llvm-strip` via `PADDLE_STRIP_MODE` (default `unneeded`; NDK app link gate in `./build`) |
| **Build NDK** | **r28c** verified (`PADDLE_NDK_VERSION=r28c`, image `ve-paddle-ndk28c`) |
| **Tailor inputs** | `third_party/paddle-models` only: arm64/armv7 `artifact/tailor/{armv8,armv7}`, x86_64 `src/x86_64`; no fallback (missing = FAIL) |

### Verified products (shipped pin)

Sizes are written by `./third_party/paddle/record-sizes` from `artifact/jni` after a rebuild; this table is the only place they are documented.

| ABI | Profile | jni | light | Notes |
|-----|---------|-----|-------|--------|
| arm64-v8a | tailor + fp16 | 1924376 B | 1900696 B | Union-tailored (v3 + v5/v6 ops, plus server-rec `elementwise_pow`, `sqrt`, `strided_slice`, and `elementwise_sub` fp16) with hardware fp16 def_fp16 kernels (`clip`, `erf`, `reduce_mean`, `layer_norm`, and fused activation weights) plus row-tiled FP16 conv/deconv workspaces. Light-SO sha256[:8] `ed19f41c`. |
| armeabi-v7a | **tailor** + int8 (fp32 calib) | 840604 B | 824156 B | Branch product path `prod_u8fp32_u8` (no HW fp16). |
| x86_64 | slim thin-jni | 65928 B | 10584536 B | Arm64 light-SO sha256[:8] `ed19f41c`. x86 light-SO sha256[:8] `2dc9d7e2`. Light SO rebuilt with the same slim profile. Models `paddle-models/artifact/app/x86_64/*_x86_64.nb` (u8→fp32 mid). |

**Rec-decode JNI (pin `3286394e`):**
arm64-v8a (tailor + fp16), armeabi-v7a (tailor + fp32 calib, no arm82 fp16), and x86_64 (slim) were rebuilt by `fetch-deps` from `3286394e5d8126795bfa1bd564aea34636673545`. Each jni library exports the three `PaddleRecDecode` natives.

**One arm64 JNI for all aarch64 phones** (Pixel 6 G1 through Pixel 11 G6, other aarch64). Runtime `getauxval(AT_HWCAP)` selects FP16 (`ASIMDHP`) and dotprod (`ASIMDDP`) so unknown CPU parts (e.g. Tensor G6 A725) do not disable those features; the CPU-part allow-list is only a fallback if HWCAP is 0. **SVE2 kernels are in the same SO** (`--with_arm8_sve2=ON`) with **per-TU** `-march=…+sve2` on `sve/*.cc` only; default TUs stay `-march=armv8.2-a+fp16`. Runtime `has_sve2()` / `getauxval(AT_HWCAP2)` selects SVE vs NEON. Do **not** set global `CMAKE_*_FLAGS += +sve2` (SIGILL on Pixel 6). Do not ship a G6-only / per-Tensor-gen extra SO.

**Union ARM64 FP16 Runtime Note (2026-11-24):**
The `arm64-v8a` staged libraries incorporate hardware FP16 `def_fp16` kernels for `clip`, `erf`, `reduce_mean`, and `layer_norm`, plus load-time weight FP16 conversion for fused activation operators (`fusion_elementwise_*_activation`), based on branch commit `a2a8e8f3387e58e3019903f0c6dc80737b166938` exported as `dev-ai-interaction/research/model_v5_v6_bench/patches/pr-arm-fp16-v5-v6-ops.patch`. The union tailoring covers both current production PP-OCRv3 models and prospective PP-OCRv5/v6 models with zero mid-graph float fallback kernels.

**x86_64 Buffer Reuse and Row-Tiled Conv Note (2026-11-25):**
The `x86_64` staged runtime incorporates `memory_optimize_pass` enabled on `TARGET(kX86)` for static buffer reuse and row-tiled GEMM in `conv_compute.cc` / `conv_transpose_compute.cc` when column workspace exceeds 16 MB. Patch exported as `dev-ai-interaction/research/model_v5_v6_bench/patches/pr-x86-memopt-and-tiled-conv.patch`.

**ARM64 FP16 tiled conv/deconv (2026-11-25):**
The staged `arm64-v8a` runtime row-tiles FP16 `GemmLikeConv` and `Conv2DTransposeCompute` workspaces to ≤ 16 MB (`size_t`, `sizeof(float16_t)`), guards `X_BLOCK_COMPUTE_FP16` against unsigned underflow, and replaces the `m == 1` stack VLA bias with `std::vector`. Sandbox commit `0219422d11d79869e908fc71b9787985d5472680`, patch `dev-ai-interaction/research/model_v5_v6_bench/patches/pr-arm-fp16-tiled-conv.patch`. Device RAM is not recorded here.

**CHECK text with logging off (2026-11-26):**
`LITE_WITH_LOG` stays off. `VoidifyFatal` keeps the streamed CHECK / LOG(FATAL) text and throws `PaddleLiteException`, the same exception `LogMessageFatal` throws when logging is on. `arm64-v8a` (tailor) and `x86_64` (slim) were rebuilt from `dev-ai-interaction/research/model_v5_v6_bench/paddle_lite_fp16_src`. QEMU was not run. armeabi-v7a was not rebuilt.

**Dynamic width in elementwise and reshape (2026-11-26):**
`ElementwiseOp::InferShapeImpl` no longer turns a `-1` axis into `1`. Both sides `-1` stay `-1`; one side `-1` takes the other side; a real `1` is still a broadcast. `ReshapeOp::InferShapeImpl` reads an int32 or int64 scalar whose `dims()` are empty. `arm64-v8a` (tailor) and `x86_64` (slim) were rebuilt from the same tree. Byte sizes did not change. No `.nb` file was rebuilt. QEMU was not run. armeabi-v7a was not rebuilt.

**Runtime broadcast and scalar reshape (2026-11-26):**
`get_broadcast_type` treats a `-1` axis as unknown: one side `-1` takes the other positive side before `DIM_NOT_MATCH`; both sides `-1` stay `-1` and do not fatal. A positive mismatch still fatals and names both dimension lists. An empty reshape `shape` with a one-element input is a scalar. `arm64-v8a` (tailor) and `x86_64` (slim) were rebuilt from the same tree. Arm64 light-SO sha256[:8] `a1f553cd`. x86 light-SO sha256[:8] `71769b72`. x86 jni bytes unchanged. No `.nb` file was rebuilt. QEMU was not run. armeabi-v7a was not rebuilt.

**Same-length residual add (2026-11-27):**
An elementwise pair with the same positive element count and the same last dim `C`, whose leading dims multiply to the same `T`, is a contiguous `T*C` add. The output shape is `[1, T, C]`. It is not a broadcast and does not return `DIM_NOT_MATCH`. Equal shapes stay unchanged, so two `[1, T, C]` tensors stay `[1, T, C]`. A bias with a different element count still broadcasts. `production()` throws, naming the dims, when any dim is negative or the product overflows int64, so `mutable_data` does not `malloc` that size. `arm64-v8a` (tailor) and `x86_64` (slim) were rebuilt from `dev-ai-interaction/research/model_v5_v6_bench/paddle_lite_fp16_src`. Arm64 light-SO sha256[:8] `ea6714fe`. x86 light-SO sha256[:8] `189ae388`. x86 jni bytes unchanged (55344). No `.nb` file was rebuilt. QEMU was not run. armeabi-v7a was not rebuilt.

**v6 tiny 1x5 depthwise (2026-11-27):**
FP16 depthwise keeps the fast kernels only for a square 3x3 with equal strides and a square 5x5 whose strides are both 1 or both 2. Every other shape, including `kh == 1`, `kw == 5`, and a 3x3 whose height stride differs from its width stride, packs `kh * kw` weights and calls `conv_depthwise_common`. `conv_depthwise_common` uses `strides[0]` as height and `strides[1]` as width. A 1x5 does not call `conv_depthwise_5x5s1_fp16` and does not fatal. `arm64-v8a` (tailor) was rebuilt from `dev-ai-interaction/research/model_v5_v6_bench/paddle_lite_fp16_src`. Arm64 light-SO sha256[:8] `99706cd1`. x86_64 and armeabi-v7a were not rebuilt. No `.nb` file was rebuilt. QEMU was not run.

**v6 tiny scalar depthwise (2026-11-27):**
A non-square FP16 depthwise kernel, and a kernel whose `strides[0]` differs from `strides[1]`, is computed in `conv_depthwise_common` by a scalar loop over the original `[oc, 1, kh, kw]` filter. It does not call the packed assembly in `conv_depthwise_common_fp16.cc`. `paddings[0]` and `paddings[1]` are top and bottom. `paddings[2]` and `paddings[3]` are left and right. `strides[0]` is height and `strides[1]` is width. Taps outside the input are zero. Bias is added when present. Square 3x3 and square 5x5 with equal strides stay on `DepthwiseConv`. `arm64-v8a` (tailor) was rebuilt from `dev-ai-interaction/research/model_v5_v6_bench/paddle_lite_fp16_src`. Arm64 light-SO sha256[:8] `6adb8570`. x86_64 and armeabi-v7a were not rebuilt. No `.nb` file was rebuilt. QEMU was not run.

**v6 tiny GELU constants (2026-11-27):**
FP16 elementwise add, multiply, and divide convert a `kFloat` input with `fp32_to_fp16` before the kernel reads it. A `kFP16` input is not converted. A one-element `0.5`, `1.0`, or `1.4142135` is that value in fp16, not the low 16 bits of the float32 constant. `arm64-v8a` (tailor) was rebuilt from `dev-ai-interaction/research/model_v5_v6_bench/paddle_lite_fp16_src`. Arm64 light-SO sha256[:8] `cf89af76`. x86_64 and armeabi-v7a were not rebuilt. No `.nb` file was rebuilt. QEMU was not run.

**v6 tiny fp16 batch_norm and JNI CTC (2026-11-27):**
`batch_norm` is in the fp16 weight list, so its persistable scale, bias, mean, and variance are converted with `fp32_to_fp16`. The fp16 kernel reads those four tensors as fp16 and folds the inverse-std in fp16. Recognizer CTC argmax reads a `kFP16` or `kFloat` output in place and returns the decoded text. It does not allocate a `jfloatArray` and does not change the tensor precision. The experiment recognizer turns the existing scan on for its `Run` only. The one `LITE_NAN_TRACE` line is appended to that column's `discovery_debug`. A production rec run does not scan. `arm64-v8a` (tailor) was rebuilt from `dev-ai-interaction/research/model_v5_v6_bench/paddle_lite_fp16_src`. Arm64 light-SO sha256[:8] `af051b2f`. x86_64 and armeabi-v7a were not rebuilt. No `.nb` file was rebuilt. QEMU was not run.

**v6 tiny first NaN (2026-11-27):**
`RuntimeProgram::Run` does not scan tensors unless `LITE_NAN_TRACE` is set. When it is set, the first `kFloat` or `kFP16` output that contains a NaN or an Inf prints one stderr line and later ops are not scanned. The line names the instruction index, op type, output name, shape, precision, element index, and whether each input was already bad. Values are not changed and the trace does not throw. `data()` already starts at `offset_`. The walk length is the element count from `dims()`, not `memory_size_` minus `offset_`. A sliced or shared output whose `offset_` is larger than `memory_size_` (Slice leaves `memory_size_` at 0) is still scanned. A zero-offset payload shorter than `dims()` is not read past `memory_size_`. `arm64-v8a` (tailor) was rebuilt from `dev-ai-interaction/research/model_v5_v6_bench/paddle_lite_fp16_src`. Arm64 light-SO sha256[:8] `9e7d3a5f`. x86_64 and armeabi-v7a were not rebuilt. No `.nb` file was rebuilt. QEMU was not run.

**batch_norm values on the first NaN (2026-11-27):**
The `batch_norm` trace line now includes the kernel tag and the values at the bad element. When `LITE_NAN_TRACE` is set and that first non-finite output is `batch_norm`, the one line names `kernel=fp16` or `kernel=float`, whether `scale()` ran, `is_test`, `use_global_stats`, the channel and inner sizes, epsilon, and `x`, `y`, scale, bias, mean, and variance as `prec:hex:decimal`. `wrote=1` also includes the folded scale and bias. The fp16 kernel also includes `eps16` as the bits of the fp16 epsilon. The fold and the `scale()` call are unchanged. A production rec run does not scan, and a later op does not get a second line. `arm64-v8a` (tailor) was rebuilt from `dev-ai-interaction/research/model_v5_v6_bench/paddle_lite_fp16_src`. Arm64 jni 1938072 B, light 1914392 B, light-SO sha256[:8] `0318931a`. The phone loads `libpaddle_lite_jni.so`, so both arm64 libraries were staged. x86_64 and armeabi-v7a were not rebuilt. No `.nb` file was rebuilt. QEMU was not run.

**v6 tiny fp16 batch_norm fold (2026-11-28):**
The fp16 `batch_norm` prepare fold is the float formula on fp16 weights, stored as fp16. It reads scale, bias, mean, and variance as fp16. For each channel, `inv_scale` is `1/sqrt(variance + epsilon)` with the float epsilon, `new_scale` is `inv_scale * scale`, and `new_bias` is `bias - inv_scale * scale * mean`. `Run` still calls `scale()` with that stored pair. The trace line is unchanged. `arm64-v8a` (tailor) was rebuilt from `dev-ai-interaction/research/model_v5_v6_bench/paddle_lite_fp16_src`. Arm64 jni 1938072 B, light 1914392 B, light-SO sha256[:8] `69904875`. The phone loads `libpaddle_lite_jni.so`, so both arm64 libraries were staged. x86_64 and armeabi-v7a were not rebuilt. No `.nb` file was rebuilt. QEMU was not run.

**Tailor libraries with the fp16 batch_norm fold (2026-11-28):**
These are the tailor libraries with the fp16 `batch_norm` fold above the namespace close, light `41bac46e` and jni `cbd43928`, replacing `69904875`. The phone loads `libpaddle_lite_jni.so`. x86_64 and armeabi-v7a were not replaced. No `.nb` file was rebuilt. QEMU was not run.

**v5 server rec empty squeeze rank (2026-11-27):**
An empty `squeeze` still removes size-1 dims, but keeps dim 0 when dim 0 is 1 and dropping every size-1 dim would leave rank less than 3. `[1, C, 1, W]` becomes `[1, C, W]`, so a following transpose `perm=[0, 2, 1]` is `[1, W, C]`. `[1, C, H, W]` with `H` greater than 1 still drops only the leading 1. A squeeze that names its axes is unchanged. The ARM transpose fatal still throws when the rank and the permutation differ, and the message includes the input dims and the axis list. `arm64-v8a` (tailor) and `x86_64` (slim) were rebuilt from `dev-ai-interaction/research/model_v5_v6_bench/paddle_lite_fp16_src`. Arm64 light-SO sha256[:8] `ca8f527a`. x86 light-SO sha256[:8] `9e6a6911`. x86 jni bytes unchanged (55344). No `.nb` file was rebuilt. QEMU was not run. armeabi-v7a was not rebuilt.

**ARM64 FP16 depthwise row over-read (2026-11-26):**
`conv_depthwise_5x5s1_fp16` packs `win_round = ow_round + 8`. `conv_depthwise_5x5s2_fp16` packs `win_round = ROUNDUP(2 * ow_round + 3, 4)`. The odd-`kernel_h` adaptive pool tail adds one row. `TargetWrapper<kHost>::Malloc` zeros only the bytes past the returned payload. `conv_depthwise_common_fp16`, `conv_gemmlike`, and `conv_impl_fp16.cc` are unchanged. Sandbox commit `369cc6cceb96fe1bfeb738a6355146cfb90d8c77`, patch `dev-ai-interaction/research/model_v5_v6_bench/patches/pr-arm-fp16-depthwise-overread.patch`. Byte sizes matched the tiled-conv build at that commit. A later tailor pass for `en_PP-OCRv5_server_rec` rebuilt the two arm64 libraries (table sizes; light-SO sha256[:8] `8b611907`). QEMU was not run.

**Regression note (2026-08-05):** Rebuilding arm64/x86 under NDK **r28c / clang 19** (vs pin **r20b / clang 8**) changed SO bytes and **broke** emulator First 10 pump L1 vs pin/libpin/Jul27 goldens (heatmap mass ~36k→~9–17k; cost 84.50→N/A/51). Calib stamps still present — **codegen / -ffast-math -Ofast** difference. Restored pin-era arm64+x86 artifacts; human dual-device First 10 on `v0.98-21-gbe84776b` **PASS**.

**r28c re-promote (mandatory):**
1. Docker or host recipe with **product FP** (`run-android-historical.sh` passes `--with_fast_math=OFF`; opt-out `PADDLE_ALLOW_FAST_MATH=1`).
2. `./third_party/paddle/test` (SO smoke + OCR QEMU).
3. Candidate APK + First 10 on emu (Pixel for arm64).
4. `scripts/first10-golden-compare.py --current … --golden pin_… --require-mass` **PASS**.
5. Only then update `libpin.toml` / ship jniLibs.

### Precision policy by ABI (product decision)

Target **armeabi-v7a** = real, limited **ARMv7-A head units** (not “32-bit ABI on ARMv8.2 FP16 HW”).

| ABI | Mid-graph precision | Why |
|-----|---------------------|-----|
| **arm64-v8a** | **HW fp16** (`--with_arm82_fp16=ON`) | Real half-precision NEON; matches `prod_u8fp16/*_armv8.nb` |
| **armeabi-v7a** | **fp32 calib only** (`int8/uint8→fp32`) | True v7 chips must **not** assume `ARM82_FP16` / `-march=armv8.2-a+fp16` (SIGILL risk). Soft/storage fp16 (store f16, compute via convert+fp32) is **usually worse or equal** to pure fp32 on these CPUs (convert cost, no HW half ALU). **Not worth a product soft-fp16 path.** Keep fp32 library path. |
| **x86_64 (emulator / AMD64 Android)** | **fp32 backbone after input calib** | x86 has no useful HW fp16 conv path in this stack. `opt` may advertise kFP16 so analytic quant can insert `*_to_fp16`, then **type-precision cast demotes the backbone to float** (`opt_base.cc`). Same family of limitation as “no real fp16 match on AMD64” — document, don’t chase. |

Do **not** enable `PADDLE_WITH_ARMV7_FP16` for head-unit product pins.

### Library size: tailor (where the real win is)

`LITE_BUILD_TAILOR` keeps only kernels needed by given `.nb` models. Historical sandbox sizes (Jul 2026, same class of recipe):

| ABI | Slim (full kernel set) | Tailored | Approx gain |
|-----|------------------------|----------|-------------|
| arm64-v8a | ~5.5 MB jni | **~1.6 MB** | ~3.4× smaller |
| x86_64 light | ~9.5–10 MB | (broken on NDK r28c android-x86) | pin default **slim**; `PADDLE_X86_PROFILE=tailor` experimental only |
| x86_64 jni | ~0.7 MB (or thin ~50 KB) | thin ~30–50 KB | already small wrapper |
| armeabi-v7a | ~3.0 MB | **~0.75 MB** (2026-08-04 pin) | ~4× smaller with `paddle-models` armv7 lists |

**armeabi-v7a tailor landed** (fp32 calib, no arm82 fp16): jni/light ~0.75 MB strip-unneeded with stamps `uint8_to_fp32`, `int8_to_fp32`, `fp32_to_uint8`.

**x86_64:** thin jni is already tiny. `LITE_BUILD_TAILOR` on android-x86 (NDK r28c) **drops static `KernelRegistrar`** from strip TUs (final light SO missing `fp32_to_uint8` / calib kernels) even after no-LTO and `__attribute__((used))` experiments. **Default `PADDLE_X86_PROFILE` = slim.** Revisit tailor only with a proven force-keep / whole-archive fix.

Tailor does **not** require fp16 on armv7 — tailor works with fp32 calib graphs too.

**Implemented multi-ABI tailor:** `paddle-models` packs `armv8` + `armv7` + `x86_64`; arm64 and armv7 tailor by default from `paddle-models/artifact/tailor/{armv8,armv7}` (merged lists from `fetch-deps build paddle-models`); x86_64 tailors only with `PADDLE_X86_PROFILE=tailor`, from `paddle-models/src/x86_64`. Rebuild:

```bash
./third_party/fetch-deps build paddle-models
PADDLE_ABIS="arm64-v8a armeabi-v7a x86_64" PADDLE_SKIP_IMAGE_BUILD=1 \
  PADDLE_DOCKER_IMAGE=ve-paddle-ndk28c PADDLE_NDK_VERSION=r28c \
  ./third_party/fetch-deps build --record paddle
./third_party/paddle/record-sizes
```

**Multi-ABI emulator matrix:** `docs/reference/PADDLE_ABI_EMULATOR_TEST.md`

**Authoritative process doc:** `docs/specs/PADDLE_PIN_BUILDS.md`  

---

## Reproduce (library binaries) — clean 4-PR recipe under third_party

Build runs in Docker (default **NDK r28c**, image `ve-paddle-ndk28c`, ABIs `arm64-v8a armeabi-v7a x86_64`) or host-native (`PADDLE_USE_DOCKER=0`), sources from **`third_party/paddle/src`**, products to **`src/bin/<abi>/`**.

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64   # host; container uses JDK8
./third_party/fetch-deps ro paddle
./third_party/fetch-deps build paddle-models         # arm64/armv7 lists → paddle-models/artifact/tailor/{armv8,armv7}
export PADDLE_DOCKER_IMAGE=ve-paddle-ndk28c
export PADDLE_NDK_VERSION=r28c
export PADDLE_ABIS="arm64-v8a armeabi-v7a x86_64"
# Defaults: arm64 + armv7 tailor, x86_64 slim; missing tailor input = FAIL
# export PADDLE_ARM64_PROFILE=tailor
# export PADDLE_ARMV7_PROFILE=tailor
# export PADDLE_X86_PROFILE=tailor
export PADDLE_STRIP_MODE=unneeded
export PADDLE_SKIP_IMAGE_BUILD=1
./third_party/fetch-deps build --record paddle   # ./build, then artifact/ + new sha256 in libpin.toml
./third_party/paddle/record-sizes                # sizes into the Verified products table
```

### Host-native (`PADDLE_USE_DOCKER=0`) & offline builds (F-Droid)

- `PADDLE_USE_DOCKER=0`: builds on the host toolchain using host Android NDK r28c and JDK 17 (or JDK 11+).
- **Toolchain resolution:** Automatically resolves CMake from `PATH` or Android SDK (`$ANDROID_HOME/cmake/*/bin/cmake`), and resolves `JAVA_HOME` from `readlink -f $(command -v javac)`.
- **JDK 10+ / JDK 17 compatibility:** Automatically provisions a compatibility `javah` shim under `.jdk-shims/javah` when building on JDK 10+ where `javah` was removed. `PaddlePredictor.jar` produced with JDK 17 has bytecode major version 61 (Java 17), compatible with `targetCompatibility = 17` and D8.
- **Writable workdir staging:** Cleanly stages `$PIN_SRC` into `$PIN_SRC/work/paddle-build-$ABI` with user-write permissions (`chmod -R u+w`) so CMake `tiny_publish_cxx_lib` copy operations succeed over read-only pin checkouts.
- **16KB page alignment:** NDK r28c toolchain produces verified 16KB-aligned ELF segments (`Align 0x4000` under `readelf -l`) for `arm64-v8a` and `x86_64`.
- `PADDLE_OFFLINE=1`: disables network fetching (`wget`) of third-party dependencies.
- `PADDLE_THIRD_PARTY_TARBALL=/path/to/third-party-651c7c4.tar.gz`: provides the pre-fetched official Paddle-Lite third-party dependencies tarball (cached automatically into `$SRC/work/third-party-651c7c4.tar.gz`).
- **Offline ABI boundary:** `arm64-v8a` and `armeabi-v7a` build **100% strictly offline** (`PADDLE_OFFLINE=1`) with zero external network downloads. `x86_64` requires external downloads (OpenBLAS v0.3.27, eigen3, xbyak, xxHash).
- **Debian Bookworm F-Droid buildserver packages:** `build-essential`, `cmake`, `openjdk-17-jdk`, `python3`, `qemu-user`, `qemu-user-binfmt`.

### What `./build` does (sequenced tools)

1. Resolve **tailor input** per tailored ABI (arm64/armv7 `paddle-models/artifact/tailor`, x86_64 `paddle-models/src`, or `PADDLE_TAILOR_DIR`); FAIL before any build if lists are missing; logs `paddle tailor input: abi=<abi> dir=<dir>`  
2. Ensure Docker image (`PADDLE_NDK_VERSION`, default r28c; image `ve-paddle-ndk28c`) if `PADDLE_USE_DOCKER=1`  
3. Per ABI: invoke `run-android-historical.sh` with clean PR1/PR2 build flags (`--with_fast_math=OFF --with_lto=OFF --with_gc_sections=OFF --with_benchmark=OFF`, and `--with_thin_jni=ON` for x86_64)  
4. **Tailor** when profile=tailor: `--with_strip=ON --opt_model_dir=<tailor_models>/{armv8|armv7|x86_64}`  
5. **armv7:** fp32 calib only (no `ARM82_FP16` product)  
6. Host strip per `PADDLE_STRIP_MODE` (default `--strip-unneeded`)  
7. **App NDK link gate** for every built ABI (always runs)  
8. **`./third_party/paddle/test`** (always runs): `paddle_so_smoke` ELF/stamp gate (`scripts/paddle-so-smoke.sh`, skip with `PADDLE_SKIP_SO_SMOKE=1`) and `paddle_ocr_qemu` functional OCR under QEMU (det→deskew→crop→rec, skip with `PADDLE_SKIP_OCR_QEMU=1`)

**Hardened behaviour (fails fast, no fallbacks):**

- `PADDLE_STRIP_MODE` is validated before any work (`unneeded`/`strip-unneeded`, `debug`/`strip-debug`, or `none`); any other value is an error, and a failed strip stops the build.
- The host NDK (`ANDROID_NDK_HOME`, default `~/Android/Sdk/ndk`, highest version) used by the strip step and the link gate is checked **before** builds start; a missing toolchain, `llvm-strip`, or per-ABI link-gate `clang++` is an error.
- The `scripts/` helpers must exist and `./test` must be executable; otherwise `./build` stops before building.
- Each built ABI's products under `src/bin/<abi>/` and `src/bin/PaddlePredictor.jar` are **cleared before** the build and **required (non-empty) after** it, so stale products can never pass the gates.
- The link gate always runs and `./test` is always invoked; `./build` exits non-zero if either fails (only `PADDLE_SKIP_SO_SMOKE=1` / `PADDLE_SKIP_OCR_QEMU=1` narrow what `./test` checks).
- `./test` (OCR QEMU) reads product models from `third_party/paddle-models/artifact/app/<arch>/` (missing model = error, no SKIP) and JNI from `artifact/jni` unless `PADDLE_JNI_ROOT` is set.

Standalone re-test (no rebuild): `./third_party/paddle/test`  
(SO smoke + OCR QEMU by default. Device Kotlin path: `PADDLE_OCR_FUNCTIONAL=1`.)  
Docs: `docs/reference/PADDLE_SO_SMOKE.md`

Env: `PADDLE_USE_DOCKER`, `PADDLE_ABIS`, `PADDLE_SKIP_IMAGE_BUILD`, `PADDLE_DOCKER_IMAGE`, `PADDLE_ARM64_PROFILE`, `PADDLE_ARMV7_PROFILE`, `PADDLE_X86_PROFILE`, `PADDLE_TAILOR_DIR`, `PADDLE_STRIP_MODE`, `PADDLE_NDK_VERSION`, `PADDLE_WITH_ARMV7_FP16`.

---

## Git branch stack

| Branch | Tip (short) | Role | Upstream PR |
|--------|-------------|------|-------------|
| `pr-upstream-cleanup` | `ea7612d41` | Foundational build/toolchain robustness, ARM64 safety, x86 fixes | [#10712](https://github.com/PaddlePaddle/Paddle-Lite/pull/10712) |
| `pr-x86-android-mobile-gap` | `d76d74982` | Android x86/x86_64 mobile gap, OpenBLAS, thin-jni | [#10713](https://github.com/PaddlePaddle/Paddle-Lite/pull/10713) |
| `pr-calib-safe-uint8-dequant` | `a9a254b27` | Safe int8/uint8 dequant and fp32->uint8 output calib kernels | [#10714](https://github.com/PaddlePaddle/Paddle-Lite/pull/10714) |
| `pr-opt-analytic-quant` | `aa215f58a` | **libpin git_sha**: analytic quant passes, kUInt8 stringification, zero-padded .nb header | [#10718](https://github.com/PaddlePaddle/Paddle-Lite/pull/10718) |

Zero overlay files remain under `third_party/paddle*`.

---

## What the app ships

| ABI | Product | Approx size |
|-----|---------|-------------|
| arm64-v8a | model-tailored `libpaddle_lite_jni.so` | see Verified products |
| x86_64 | thin `libpaddle_lite_jni.so` + `libpaddle_light_api_shared.so` | see Verified products |
| armeabi-v7a | tailor+int8 in default `PADDLE_ABIS` (`arm64-v8a armeabi-v7a x86_64`) | lists from `paddle-models/artifact/tailor/armv7` |

Runtime models:

| ABI | Assets | Path id |
|-----|--------|---------|
| arm64-v8a | `paddle-models/artifact/app/armv8/*_armv8.nb` (key `prod_u8fp16/`) | `uint8_fp16_u8` |
| x86_64 | `paddle-models/artifact/app/x86_64/*_x86_64.nb` (key `prod_u8fp32_u8/`) | `uint8_fp32_u8` |
| **armeabi-v7a** | `paddle-models/artifact/app/armv7/*_armv7.nb` (key `prod_u8fp32_u8/`) | `uint8_fp32_u8` |

Rebuild models: `./third_party/fetch-deps build paddle-models` (see `third_party/paddle-models/SOURCE.md`). Models are embedded via CMake `.incbin`, not copied into `app/`.

---

## Model / tailor inputs (separate pin)

| Pin | Role |
|-----|------|
| `third_party/paddle-models` | Non-git `[[source]]` pack: seed packs + rebuilt armv8/armv7 `.tailored_*` (`artifact/tailor`) for **library** tailor |
| `third_party/paddle-models/artifact/app/` | **Runtime** OCR models, embedded in `libpaddle_models.so` (CMake `.incbin`) |

v4 mobile dets live in `exp_det_ab_unscheduled` and are not in the APK.

```bash
./third_party/fetch-deps ro paddle-models
```

See `docs/specs/PADDLE_PIN_BUILDS.md` and `third_party/paddle-models/SOURCE.md`.
