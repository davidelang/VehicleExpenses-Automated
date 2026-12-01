#!/usr/bin/env bash
# Build paddle_so_smoke for arm64-v8a, armeabi-v7a, x86_64 (NDK, preferably static).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
OUT="${OUT:-$HERE/out}"
VE_ROOT=$(cd "$HERE/../../../.." && pwd)
resolve_ndk() {
  local env_ndk="${ANDROID_NDK_HOME:-${ANDROID_NDK:-}}"
  if [[ -n "$env_ndk" && -d "$env_ndk" ]]; then
    if [[ -d "$env_ndk/toolchains/llvm/prebuilt/linux-x86_64" ]]; then
      echo "$env_ndk"
      return 0
    fi
    local highest
    highest=$(ls -d "$env_ndk"/*/toolchains/llvm/prebuilt/linux-x86_64 2>/dev/null | sort -V | tail -1 || true)
    if [[ -n "$highest" ]]; then
      (cd "$highest/../../../.." && pwd)
      return 0
    fi
  fi

  local sdk_prop=""
  if [[ -f "$VE_ROOT/local.properties" ]]; then
    sdk_prop=$(sed -n 's/^sdk\.dir=//p' "$VE_ROOT/local.properties" | tr -d '\r')
  fi

  local cand_dirs=(
    ${ANDROID_HOME:+"$ANDROID_HOME/ndk"}
    ${ANDROID_SDK_ROOT:+"$ANDROID_SDK_ROOT/ndk"}
    ${sdk_prop:+"$sdk_prop/ndk"}
    "$HOME/Android/Sdk/ndk"
  )

  for d in "${cand_dirs[@]}"; do
    [[ -d "$d" ]] || continue
    local match
    match=$(ls -d "$d"/*/toolchains/llvm/prebuilt/linux-x86_64 2>/dev/null | sort -V | tail -1 || true)
    if [[ -n "$match" ]]; then
      (cd "$match/../../../.." && pwd)
      return 0
    fi
  done
  return 1
}
NDK=$(resolve_ndk || true)
if [[ -z "$NDK" || ! -d "$NDK" ]]; then
  echo "ERROR: set ANDROID_NDK_HOME to NDK r26+ (have app link-gate NDK28)" >&2
  exit 1
fi
PRE="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
if [[ ! -d "$PRE" ]]; then
  echo "ERROR: NDK prebuilt missing at $PRE" >&2
  exit 1
fi
API="${PADDLE_SMOKE_API:-26}"
SRC="$HERE/smoke_main.cpp"
mkdir -p "$OUT"

build_one() {
  local abi=$1 cxx=$2
  local out="$OUT/paddle_so_smoke.$abi"
  echo "Building $out (static) with $cxx ..."
  # Static: runs under qemu-user without Android /system/bin/linker.
  if ! "$cxx" -std=c++17 -O2 -static -o "$out" "$SRC" 2>"$OUT/build.$abi.log"; then
    echo "static link failed for $abi — trying dynamic (needs Android linker to run)" >&2
    "$cxx" -std=c++17 -O2 -o "$out" "$SRC" -ldl 2>>"$OUT/build.$abi.log"
  fi
  chmod +x "$out"
  file "$out" | sed 's/^/  /'
}

build_one arm64-v8a "$PRE/bin/aarch64-linux-android${API}-clang++"
build_one armeabi-v7a "$PRE/bin/armv7a-linux-androideabi${API}-clang++"
build_one x86_64 "$PRE/bin/x86_64-linux-android${API}-clang++"

echo "OK built:"
ls -lh "$OUT"/paddle_so_smoke.*
