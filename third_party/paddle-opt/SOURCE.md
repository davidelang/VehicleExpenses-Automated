# paddle-opt — host linux-x86_64 Paddle-Lite `opt`

Builds only the host model optimizer (`opt`) used by `third_party/paddle-models` to
write the `.nb` models. Same Paddle-Lite pin as `third_party/paddle`
(`git_sha` `aa215f58ad84dce373270bfd70b39ac1645814b1` on `track_branch = "pr-opt-analytic-quant"`);
the local checkout comes from the host repo named by `host_repo = "paddle"` (no network clone when it is missing).

Build order: **paddle-opt → paddle-models → paddle** (the library tailor consumes the
kernel/ops lists that paddle-models writes with this opt).

## Zero overlays (4-PR clean stack)

All custom modifications are natively merged into the 4-PR git stack (`aa215f58ad84dce373270bfd70b39ac1645814b1`):
- PR1 (#10712): Modern NDK/CMake compatibility, `-DLITE_WITH_FAST_MATH=OFF`, `-DLITE_WITH_BENCHMARK=OFF`.
- PR2 (#10713): Android x86/x86_64 mobile gap.
- PR3 (#10714): Safe int8/uint8 dequant and output calib kernels.
- PR4 (#10718):
  - Analytic input quant and output calib MIR passes and CLI flags (`--analytic_input_quant`, `--analytic_input_dtype`, `--analytic_input_mean`, `--analytic_input_std`, `--output_calib_precision`).
  - `"kUInt8"` and `"kFP64"` precision stringification in `lite/api/paddle_place.cc`.
  - Zero-padded `opt_version` 16-byte header in `lite/model_parser/model_parser.cc` (`VE_ZERO_PADDED_OPT_VERSION`) for deterministic `.nb` serialization.

No overlays, patchers, or `sed` mutations are needed at build time.

## Build

```bash
./third_party/fetch-deps ro paddle-opt
./third_party/fetch-deps build --record paddle-opt
```

Supports both Docker (`PADDLE_USE_DOCKER=1`, default when Docker daemon is reachable) and host-native (`PADDLE_USE_DOCKER=0`) builds:
- Docker image `ve-paddle-ndk28c` (override with `PADDLE_DOCKER_IMAGE`).
- Host-native builds compile into `src/work/build-opt` using the host toolchain and CMake.
- Automatic CMake resolution: searches `PATH`, then `$ANDROID_HOME/cmake/*/bin/cmake`, `$ANDROID_SDK_ROOT`, and `local.properties`.
- Isolated staging: copies clean source into `src/work/src-opt` with user-write permissions (`chmod -R u+w`); `src/` outside gitignored `bin/` and `work/` is never mutated.
- Python resolution: resolves Python < 3.14 (preferring `PADDLE_PY`, active `python3` on `PATH` if `< 3.14`, or versioned `python3.{13,12,11,10}`) to prevent Paddle-Lite's `lite/tools/cmake_tools/ast.py` from shadowing the Python 3.14 standard library `ast` module.
- Host compiler compatibility: supports modern GCC (including GCC 15 via `-include cstdint -std=c++14 -Wno-error`).
- Isolated `HOME`: sets `HOME="$WORK/home"` to avoid permission errors when CMake packages (such as gflags) attempt to register in `$HOME/.cmake/packages/`.
- `-ffast-math` is disabled via `-DLITE_WITH_FAST_MATH=OFF` unless `PADDLE_ALLOW_FAST_MATH=1`.
- Benchmark binary is disabled via `-DLITE_WITH_BENCHMARK=OFF`.
- Gates: `strings opt` contains `analytic_input_mean`, `analytic_input_std`,
`analytic_input_quant_pass`, `output_calib_pass`, `kUInt8`; `opt --help` lists
`--analytic_input_mean`; then `build-opt: OK`.

Artifact: `src/bin/linux-x86_64/opt` → `artifact/linux-x86_64/opt` (sha256 recorded by
`--record`; consumed by `paddle-models` `[[source]] path = "tools/opt"`).

## Offline builds (F-Droid)

- `PADDLE_OFFLINE=1`: disables network fetching (`wget`) of third-party libraries.
- `PADDLE_THIRD_PARTY_TARBALL=/path/to/third-party-651c7c4.tar.gz`: provides the pre-fetched official Paddle-Lite third-party dependencies tarball.
