#!/usr/bin/env bash
# VE Android build (slim or tailor).
# Built from clean 4-PR stack (zero overlays, zero Python patchers, zero sed mutations).
#
# Env: ABI, ARCH, EXTRA_FLAGS, PADDLE_PROFILE=slim|tailor
#      PADDLE_USE_DOCKER=1|0
# Docker mode: PIN_SRC=/pin-src, OUTPUT_DIR=/output, TAILOR_BASE=/tailor_models, HOST_UID, HOST_GID
# Host mode:   PIN_SRC, OUTPUT_DIR, TAILOR_MODELS_DIR, NDK_ROOT, JAVA_HOME
set -euo pipefail
: "${ABI:?}"
: "${ARCH:?}"
PROFILE=${PADDLE_PROFILE:-slim}

PADDLE_USE_DOCKER="${PADDLE_USE_DOCKER:-1}"
if [[ "$PADDLE_USE_DOCKER" == "1" ]]; then
  : "${HOST_UID:?HOST_UID required (products in /output must be owned by the host build user)}"
  : "${HOST_GID:?HOST_GID required}"
  PIN_SRC="${PIN_SRC:-/pin-src}"
  OUTPUT_DIR="${OUTPUT_DIR:-/output}"
  TAILOR_BASE="${TAILOR_MODELS_DIR:-/tailor_models}"
  WORKDIR=/workspace/Paddle-Lite
else
  PIN_SRC="${PIN_SRC:?PIN_SRC required in host mode}"
  OUTPUT_DIR="${OUTPUT_DIR:?OUTPUT_DIR required in host mode}"
  TAILOR_BASE="${TAILOR_MODELS_DIR:-}"
  WORKDIR="$PIN_SRC/work/paddle-build-$ABI"
fi

rm -rf "$WORKDIR"
mkdir -p "$WORKDIR"

# Host-mode fallback: provide a javah shim when building with JDK 10+ (where javah was removed)
if [[ "$PADDLE_USE_DOCKER" == "0" ]]; then
  mkdir -p "$WORKDIR/.home"
  export HOME="$WORKDIR/.home"
  if ! command -v javah >/dev/null 2>&1 && [[ ! -x "${JAVA_HOME:-}/bin/javah" ]]; then
    mkdir -p "$WORKDIR/.jdk-shims"
    cat > "$WORKDIR/.jdk-shims/javah" <<'SHIM'
#!/usr/bin/env bash
# Compatibility shim for JDK 10+ where javah was removed.
# lite/api/android/jni/native headers are already pre-generated in tree.
out_file=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    -o) out_file="$2"; shift 2 ;;
    *) shift ;;
  esac
done
if [[ -n "$out_file" ]]; then
  mkdir -p "$(dirname "$out_file")"
  [[ -f "$out_file" ]] || touch "$out_file"
fi
exit 0
SHIM
    chmod +x "$WORKDIR/.jdk-shims/javah"
    export PATH="$WORKDIR/.jdk-shims:$PATH"
  fi
fi
# copy pin tree (writable work); products go to /output only
tar -C "$PIN_SRC" --exclude=./bin --exclude=./work --exclude=./build -cf - . | tar -C "$WORKDIR" -xf -
chmod -R u+w "$WORKDIR" 2>/dev/null || true
cd "$WORKDIR"

# third-party libs: pin may ship empty placeholders; fetch official tarball when incomplete.
# Preserve pin flatbuffers pre-build (DENSE_TENSOR) across fetch.
need_tp=0
if [[ ! -d third-party ]]; then
  need_tp=1
elif [[ ! -f third-party/gflags/CMakeLists.txt && ! -f third-party/gflags/CMakeLists.txt.in ]]; then
  need_tp=1
fi
if [[ "$need_tp" -eq 1 ]]; then
  TP_TAR=""
  if [[ -n "${PADDLE_THIRD_PARTY_TARBALL:-}" && -f "$PADDLE_THIRD_PARTY_TARBALL" ]]; then
    TP_TAR="$PADDLE_THIRD_PARTY_TARBALL"
  elif [[ -f "$PIN_SRC/work/third-party-651c7c4.tar.gz" ]]; then
    TP_TAR="$PIN_SRC/work/third-party-651c7c4.tar.gz"
  elif [[ "${PADDLE_OFFLINE:-0}" == "1" ]]; then
    echo "ERROR: PADDLE_OFFLINE=1 and third-party tarball missing; set PADDLE_THIRD_PARTY_TARBALL" >&2
    exit 1
  fi
  FBS_SAVE=""
  if [[ -d third-party/flatbuffers/pre-build ]]; then
    FBS_SAVE="$WORKDIR/fbs_save_$$"
    mkdir -p "$FBS_SAVE"
    cp -a third-party/flatbuffers/pre-build "$FBS_SAVE/"
    echo "  saved pin flatbuffers pre-build (DENSE_TENSOR schema)"
  fi
  rm -rf third-party
  if [[ -n "$TP_TAR" && -f "$TP_TAR" ]]; then
    echo "Reusing cached third-party tarball ($TP_TAR) …"
    mkdir -p third-party
    tar -xzf "$TP_TAR" -C third-party --strip-components=1
  else
    echo "Fetching Paddle-Lite third-party-651c7c4.tar.gz …"
    wget -q -O "$WORKDIR/tp.tgz" https://paddlelite-data.bj.bcebos.com/third_party_libs/third-party-651c7c4.tar.gz
    mkdir -p third-party
    tar -xzf "$WORKDIR/tp.tgz" -C third-party --strip-components=1
    if [[ -d "$PIN_SRC/work" ]]; then
      cp "$WORKDIR/tp.tgz" "$PIN_SRC/work/third-party-651c7c4.tar.gz" 2>/dev/null || true
    fi
    rm -f "$WORKDIR/tp.tgz"
  fi
  if [[ -n "$FBS_SAVE" && -d "$FBS_SAVE/pre-build" ]]; then
    mkdir -p third-party/flatbuffers
    rm -rf third-party/flatbuffers/pre-build
    cp -a "$FBS_SAVE/pre-build" third-party/flatbuffers/pre-build
    rm -rf "$FBS_SAVE"
    echo "  restored pin flatbuffers pre-build over tarball"
  fi
fi

# Map ARCH/ABI → subdirectory under tailor models (paddle-models pin layout).
tailor_subdir_for() {
  case "$1" in
    armv8|arm64-v8a) echo armv8 ;;
    armv7|armeabi-v7a) echo armv7 ;;
    x86_64|x86) echo x86_64 ;;
    *) echo "$1" ;;
  esac
}

STRIP_FLAGS=""
if [[ "$PROFILE" == "tailor" ]]; then
  TAILOR_SUB="$(tailor_subdir_for "$ARCH")"
  if [[ -z "$TAILOR_BASE" || ! -d "$TAILOR_BASE/$TAILOR_SUB" ]]; then
    echo "FAIL: tailor profile needs $TAILOR_BASE/$TAILOR_SUB (.nb + .tailored_*)" >&2
    exit 1
  fi
  if [[ ! -f "$TAILOR_BASE/$TAILOR_SUB/.tailored_kernels_list" ]]; then
    echo "FAIL: missing $TAILOR_BASE/$TAILOR_SUB/.tailored_kernels_list" >&2
    exit 1
  fi
  STRIP_FLAGS="--with_strip=ON --opt_model_dir=$TAILOR_BASE/$TAILOR_SUB"
  echo "PROFILE=tailor (LITE_BUILD_TAILOR opt_model_dir=$TAILOR_BASE/$TAILOR_SUB)"
else
  echo "PROFILE=slim (tiny_publish, full kernel set, host strip-unneeded later)"
fi

# Clean flags without sed mutations
FAST_MATH_FLAG="--with_fast_math=OFF"
if [[ "${PADDLE_ALLOW_FAST_MATH:-0}" == "1" ]]; then
  FAST_MATH_FLAG="--with_fast_math=ON"
fi
LTO_FLAG="--with_lto=OFF"
GC_FLAG="--with_gc_sections=OFF"
if [[ "$ARCH" == "x86_64" || "$ARCH" == "x86" ]]; then
  THIN_JNI_FLAG="--with_thin_jni=ON"
else
  THIN_JNI_FLAG="--with_thin_jni=OFF"
fi

chmod -R u+w "$WORKDIR" 2>/dev/null || true
chmod +x lite/tools/build_android.sh 2>/dev/null || true

# shellcheck disable=SC2086
./lite/tools/build_android.sh --arch="$ARCH" --toolchain=clang \
  --with_java=ON --with_cv=OFF --with_extra=ON --with_log=OFF \
  --with_benchmark=OFF \
  --android_stl=c++_static \
  --with_exception=ON \
  $FAST_MATH_FLAG \
  $LTO_FLAG \
  $GC_FLAG \
  $THIN_JNI_FLAG \
  ${EXTRA_FLAGS:-} \
  ${STRIP_FLAGS:-}

echo "build_android.sh finished (pwd=$(pwd)); harvesting products…"

# Always try to harvest products into output (even if a later step fails).
copy_products_to_output() {
  local abi="${ABI:-unknown}"
  local bd jni light jar
  mkdir -p "$OUTPUT_DIR/$abi"
  # Prefer newest build.lite.android.* dir (avoid ls/glob parse edge cases).
  bd="$(find . -maxdepth 1 -type d -name 'build.lite.android.*' -printf '%T@ %p\n' \
    | sort -nr | head -1 | cut -d' ' -f2-)"
  if [[ -z "$bd" || ! -d "$bd" ]]; then
    echo "copy_products: no build.lite.android.* under $(pwd)" >&2
    return 1
  fi
  echo "copy_products: BUILD_DIR=$bd"
  jni="$(find "$bd" -name 'libpaddle_lite_jni.so' -print -quit)"
  light="$(find "$bd" -name 'libpaddle_light_api_shared.so' -print -quit)"
  jar="$(find "$bd" -name 'PaddlePredictor.jar' -print -quit)"
  if [[ -n "$jni" && -f "$jni" ]]; then
    cp -f "$jni" "$OUTPUT_DIR/$abi/libpaddle_lite_jni.so"
    echo "copy_products: jni $(stat -c%s "$OUTPUT_DIR/$abi/libpaddle_lite_jni.so") bytes"
  else
    echo "copy_products: jni missing under $bd" >&2
    find "$bd" -name '*.so' | head -40 >&2
    return 1
  fi
  if [[ -n "$light" && -f "$light" ]]; then
    cp -f "$light" "$OUTPUT_DIR/$abi/libpaddle_light_api_shared.so"
    echo "copy_products: light $(stat -c%s "$OUTPUT_DIR/$abi/libpaddle_light_api_shared.so") bytes"
  fi
  if [[ -n "$jar" && -f "$jar" ]]; then
    cp -f "$jar" "$OUTPUT_DIR/PaddlePredictor.jar"
  fi
  return 0
}

copy_products_to_output || {
  echo "FAIL: could not copy paddle products for ABI=$ABI" >&2
  exit 1
}

if [[ "$PADDLE_USE_DOCKER" == "1" && -n "${HOST_UID:-}" && -n "${HOST_GID:-}" ]]; then
  chown -R "$HOST_UID:$HOST_GID" "$OUTPUT_DIR"
fi

echo "=== kernel string checks ($ABI profile=$PROFILE) ==="
CHECKS=()
[[ -f "$OUTPUT_DIR/$ABI/libpaddle_light_api_shared.so" ]] && CHECKS+=("$OUTPUT_DIR/$ABI/libpaddle_light_api_shared.so")
[[ -f "$OUTPUT_DIR/$ABI/libpaddle_lite_jni.so" ]] && CHECKS+=("$OUTPUT_DIR/$ABI/libpaddle_lite_jni.so")

stamp_present() {
  local need="$1" f
  for f in "${CHECKS[@]}"; do
    grep -aFq "$need" "$f" 2>/dev/null && return 0
  done
  return 1
}

fail=0
case "$ABI" in
  arm64-v8a)
    # HW fp16 prod path
    for need in uint8_to_fp16 fp32_to_uint8; do
      if stamp_present "$need"; then echo "  PASS  $need"
      else echo "  FAIL  $need (arm64 fp16 prod)"; fail=1; fi
    done
    ;;
  armeabi-v7a)
    # True v7: fp32 calib only (no ARM82_FP16 product)
    for need in uint8_to_fp32 int8_to_fp32 fp32_to_uint8; do
      if stamp_present "$need"; then echo "  PASS  $need"
      else echo "  FAIL  $need (armv7 fp32 calib)"; fail=1; fi
    done
    for need in uint8_to_fp16 int8_to_fp16; do
      if stamp_present "$need"; then echo "  WARN  $need present (unexpected on true-v7 product)"
      else echo "  SKIP  $need (not product on armv7)"; fi
    done
    ;;
  x86_64|x86)
    # Soft input calib may expose fp16 stamps on light; backbone is float
    for need in fp32_to_uint8; do
      if stamp_present "$need"; then echo "  PASS  $need"
      else echo "  FAIL  $need (x86)"; fail=1; fi
    done
    for need in uint8_to_fp32 int8_to_fp32 uint8_to_fp16 int8_to_fp16; do
      if stamp_present "$need"; then echo "  PASS  $need"
      else echo "  SKIP  $need (optional on x86 thin/tailor)"; fi
    done
    ;;
  *)
    echo "FAIL: unknown ABI $ABI" >&2
    exit 1
    ;;
esac
[[ "$fail" -eq 0 ]] || exit 1

echo "  STATUS: PASS ($ABI profile=$PROFILE)"
ls -lh "$OUTPUT_DIR/$ABI/"
echo "HISTORICAL_BUILD_DONE abi=$ABI profile=$PROFILE"
