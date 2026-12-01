#!/usr/bin/env bash
# OpenCV Android fat libopencv_java4.so (core+imgproc+imgcodecs), 16KB pages, and source-built opencv-java.jar.
# Expects: third_party/opencv/src = git tree at lock pin.
# Creates writable src/build and src/bin only.
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
TP_ROOT=$(cd "$SCRIPT_DIR/.." && pwd)
REPO_ROOT=$(cd "$TP_ROOT/../.." && pwd)
SRC=${OPENCV_SRC:-"$TP_ROOT/src"}

EXPECTED_SHA=${OPENCV_EXPECTED_SHA:-}
if [[ -z "$EXPECTED_SHA" && -f "$TP_ROOT/libpin.toml" ]]; then
  EXPECTED_SHA=$(sed -n -e 's/^[[:space:]]*git_sha[[:space:]]*=[[:space:]]*["'\'']\([^"'\'']*\)["'\''].*/\1/p' "$TP_ROOT/libpin.toml" | head -1)
fi

[[ -d "$SRC/.git" || -f "$SRC/.git" ]] || {
  echo "ERROR: no git tree at $SRC — run: ./third_party/fetch-deps ro opencv" >&2
  exit 1
}
HEAD=$(git -C "$SRC" rev-parse HEAD)
if [[ -n "$EXPECTED_SHA" && "$HEAD" != "$EXPECTED_SHA" && "$HEAD" != "$EXPECTED_SHA"* ]]; then
  # allow short prefix match
  if [[ "${HEAD:0:12}" != "${EXPECTED_SHA:0:12}" ]]; then
    echo "WARNING: src HEAD=$HEAD expected $EXPECTED_SHA" >&2
  fi
fi

if [[ -z "${ANDROID_HOME:-}" || ! -d "$ANDROID_HOME" ]]; then
  if [[ -f "$REPO_ROOT/local.properties" ]]; then
    SDK_DIR=$(sed -n -e 's/^[[:space:]]*sdk\.dir[[:space:]]*=[[:space:]]*//p' "$REPO_ROOT/local.properties" | sed -e 's/\\:/:/g' -e 's/\\\\/\\/g')
    if [[ -n "$SDK_DIR" && -d "$SDK_DIR" ]]; then
      ANDROID_HOME="$SDK_DIR"
    fi
  fi
fi
ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
[[ -d "$ANDROID_HOME" ]] || { echo "ERROR: ANDROID_HOME not found: $ANDROID_HOME" >&2; exit 1; }
export ANDROID_HOME

if ! command -v cmake >/dev/null 2>&1; then
  SDK_CMAKE=$(ls -d "$ANDROID_HOME/cmake"/*/bin 2>/dev/null | sort -V | tail -1 || true)
  [[ -n "${SDK_CMAKE:-}" ]] && export PATH="$SDK_CMAKE:$PATH"
fi
command -v cmake >/dev/null || { echo "ERROR: cmake not found" >&2; exit 1; }

NDK=${ANDROID_NDK_HOME:-}
if [[ -z "$NDK" || ! -d "$NDK" ]]; then
  NDK=$(ls -d "$ANDROID_HOME/ndk"/* 2>/dev/null | sort -V | tail -1 || true)
fi
[[ -d "$NDK" ]] || { echo "ERROR: NDK not found" >&2; exit 1; }
export ANDROID_NDK_HOME="$NDK"
export JAVA_HOME=${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}

# Writable build/bin under src (RO pin may need parent briefly writable)
ensure_dir_rw() {
  local d="$1"
  if mkdir -p "$d" 2>/dev/null && [[ -w "$d" ]]; then return 0; fi
  chmod u+w "$SRC" 2>/dev/null || true
  mkdir -p "$d"
  chmod u+w "$d"
}

ensure_dir_rw "$SRC/build"
ensure_dir_rw "$SRC/bin"

OPENCV_MODULES=${OPENCV_MODULES:-core,imgproc,imgcodecs,java,java_bindings_generator}
API_LEVEL=${ANDROID_API_LEVEL:-24}
PAGE_FLAGS="-Wl,-z,max-page-size=16384"
COMMON_C_FLAGS="-fdata-sections -ffunction-sections -fvisibility=hidden"
COMMON_LD_FLAGS="${PAGE_FLAGS} -Wl,--gc-sections -Wl,--as-needed"

if [[ -n "${OPENCV_ABIS:-}" ]]; then
  # shellcheck disable=SC2206
  ABIS=($OPENCV_ABIS)
else
  ABIS=(arm64-v8a armeabi-v7a x86_64)
fi

NPROCS=$(nproc 2>/dev/null || echo 4)
DEFAULT_JOBS=$(( NPROCS > 8 ? 8 : NPROCS ))
JOBS=${OPENCV_JOBS:-$DEFAULT_JOBS}

echo "OpenCV src=$SRC head=$(git -C "$SRC" rev-parse --short HEAD)"
echo "NDK=$NDK modules=$OPENCV_MODULES abis=${ABIS[*]} jobs=$JOBS"

ANT_ARGS=()
if command -v ant >/dev/null 2>&1; then
  ANT_ARGS+=("-DANT_EXECUTABLE=$(command -v ant)")
fi

for ABI in "${ABIS[@]}"; do
  # OpenCV-style out-of-source binary dir under src/build
  BUILD_DIR="$SRC/build/$ABI"
  DEST_BIN="$SRC/bin/$ABI"
  ensure_dir_rw "$BUILD_DIR"
  ensure_dir_rw "$DEST_BIN"
  rm -rf "$BUILD_DIR"
  mkdir -p "$BUILD_DIR" "$DEST_BIN"

  case "$ABI" in
    arm64-v8a)   EXTRA_C="$COMMON_C_FLAGS -O3" ;;
    x86_64)      EXTRA_C="$COMMON_C_FLAGS -O2 -mno-avx512f" ;;
    armeabi-v7a) EXTRA_C="$COMMON_C_FLAGS -O2" ;;
    *)           EXTRA_C="$COMMON_C_FLAGS -O2" ;;
  esac

  ANDROID_BASE="$BUILD_DIR/opencv_android"
  mkdir -p "$ANDROID_BASE"

  echo "=== Configure $ABI ==="
  cmake -S "$SRC" -B "$BUILD_DIR" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM="android-$API_LEVEL" \
    -DANDROID_STL=c++_shared \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_C_FLAGS_RELEASE="$EXTRA_C" \
    -DCMAKE_CXX_FLAGS_RELEASE="$EXTRA_C" \
    -DCMAKE_SHARED_LINKER_FLAGS_RELEASE="$COMMON_LD_FLAGS" \
    -DCMAKE_MODULE_LINKER_FLAGS_RELEASE="$COMMON_LD_FLAGS" \
    -DCMAKE_EXE_LINKER_FLAGS_RELEASE="$COMMON_LD_FLAGS" \
    -DBUILD_SHARED_LIBS=OFF \
    -DBUILD_FAT_JAVA_LIB=ON \
    -DBUILD_opencv_world=OFF \
    -DBUILD_opencv_java=ON \
    -DBUILD_ANDROID_PROJECTS=OFF \
    -DBUILD_ANDROID_EXAMPLES=OFF \
    -DBUILD_TESTS=OFF \
    -DBUILD_PERF_TESTS=OFF \
    -DBUILD_EXAMPLES=OFF \
    -DBUILD_DOCS=OFF \
    -DBUILD_opencv_apps=OFF \
    -DBUILD_LIST="$OPENCV_MODULES" \
    -DWITH_OPENCL=OFF \
    -DWITH_IPP=OFF \
    -DWITH_CUDA=OFF \
    -DWITH_ITT=OFF \
    -DWITH_PROTOBUF=OFF \
    -DWITH_QUIRC=OFF \
    -DWITH_TIFF=OFF \
    -DWITH_OPENEXR=OFF \
    -DWITH_IMGCODEC_HDR=OFF \
    -DWITH_IMGCODEC_SUNRASTER=OFF \
    -DWITH_IMGCODEC_PXM=OFF \
    -DWITH_IMGCODEC_PFM=OFF \
    "${ANT_ARGS[@]}" \
    -DJava_JAVA_EXECUTABLE="$JAVA_HOME/bin/java" \
    -DJava_JAVAC_EXECUTABLE="$JAVA_HOME/bin/javac" \
    -DANDROID_BUILD_BASE_DIR="$ANDROID_BASE" \
    -DINSTALL_CREATE_DISTRIB=ON

  echo "=== Build $ABI (opencv_java) with -j$JOBS ==="
  cmake --build "$BUILD_DIR" -j"$JOBS" --target opencv_java

  found=$(find "$BUILD_DIR" -name 'libopencv_java4.so' 2>/dev/null | head -1 || true)
  [[ -n "$found" ]] || found=$(find "$BUILD_DIR" -name 'libopencv_java*.so' 2>/dev/null | head -1 || true)
  [[ -n "$found" ]] || { echo "ERROR: no libopencv_java*.so for $ABI" >&2; exit 1; }

  cp -f "$found" "$DEST_BIN/libopencv_java4.so"
  STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
  [[ -x "$STRIP" ]] && "$STRIP" --strip-unneeded "$DEST_BIN/libopencv_java4.so" || true

  # Verify 16KB (0x4000) ELF alignment
  readelf -lW "$DEST_BIN/libopencv_java4.so" | awk '
    $1 == "LOAD" {
      align = $NF;
      val = strtonum(align);
      if (val < 16384) {
        printf "ERROR: LOAD segment alignment %s (%d) < 16384 in %s\n", align, val, FILENAME;
        bad = 1;
      }
    }
    END {
      if (bad) exit 1;
    }
  ' || { echo "ERROR: 16KB alignment check failed for $DEST_BIN/libopencv_java4.so" >&2; exit 1; }

  echo "OK $DEST_BIN/libopencv_java4.so ($(stat -c%s "$DEST_BIN/libopencv_java4.so") bytes, 16KB aligned)"
done

echo "=== Build opencv-java.jar from source ==="
FIRST_BUILD_DIR="$SRC/build/${ABIS[0]}"
GEN_DIR="$FIRST_BUILD_DIR/modules/java_bindings_generator/gen"
[[ -d "$GEN_DIR" ]] || { echo "ERROR: generated Java sources not found at $GEN_DIR" >&2; exit 1; }

ANDROID_JAR=$(ls -d "$ANDROID_HOME/platforms/android-"*/android.jar 2>/dev/null | sort -V | tail -1 || true)
[[ -n "$ANDROID_JAR" && -f "$ANDROID_JAR" ]] || {
  echo "ERROR: android.jar not found under $ANDROID_HOME/platforms/" >&2
  exit 1
}
echo "Using android.jar: $ANDROID_JAR"

JAVA_CLASSES_DIR="$SRC/build/java_classes"
JAVA_SOURCES_LIST="$SRC/build/java_sources.txt"
rm -rf "$JAVA_CLASSES_DIR" "$JAVA_SOURCES_LIST"
mkdir -p "$JAVA_CLASSES_DIR"

find "$GEN_DIR/java" -name "*.java" | sort > "$JAVA_SOURCES_LIST"

for helper in OpenCVLoader.java StaticHelper.java Utils.java; do
  helper_path="$GEN_DIR/android/java/org/opencv/android/$helper"
  if [[ ! -f "$helper_path" ]]; then
    if [[ -f "$SRC/modules/java/generator/android/java/org/opencv/android/$helper" ]]; then
      helper_path="$SRC/modules/java/generator/android/java/org/opencv/android/$helper"
    fi
  fi
  [[ -f "$helper_path" ]] || { echo "ERROR: missing helper $helper" >&2; exit 1; }
  echo "$helper_path" >> "$JAVA_SOURCES_LIST"
done

echo "Compiling $(wc -l < "$JAVA_SOURCES_LIST") Java source files into $JAVA_CLASSES_DIR..."
"$JAVA_HOME/bin/javac" --release 8 -encoding UTF-8 -cp "$ANDROID_JAR" -d "$JAVA_CLASSES_DIR" @"$JAVA_SOURCES_LIST"

JAR_DEST="$SRC/bin/opencv-java.jar"
rm -f "$JAR_DEST"
"$JAVA_HOME/bin/jar" cf "$JAR_DEST" -C "$JAVA_CLASSES_DIR" .

echo "Verifying $JAR_DEST..."
JAR_TF=$("$JAVA_HOME/bin/jar" tf "$JAR_DEST")
for required_class in \
  "org/opencv/core/Mat.class" \
  "org/opencv/imgproc/Imgproc.class" \
  "org/opencv/imgcodecs/Imgcodecs.class" \
  "org/opencv/android/OpenCVLoader.class" \
  "org/opencv/android/StaticHelper.class" \
  "org/opencv/android/Utils.class"; do
  if ! echo "$JAR_TF" | grep -q "^$required_class$"; then
    echo "ERROR: $JAR_DEST missing required class $required_class" >&2
    exit 1
  fi
done
echo "OK $JAR_DEST ($(stat -c%s "$JAR_DEST") bytes)"

cat > "$SRC/bin/BUILD_INFO.txt" <<EOF
opencv_expected_sha=$EXPECTED_SHA
opencv_src_head=$(git -C "$SRC" rev-parse HEAD)
modules=$OPENCV_MODULES
abis=${ABIS[*]}
ndk=$NDK
page_flags=$PAGE_FLAGS
built_at=$(date -Iseconds)
EOF
echo "Done — products under $SRC/bin/<abi>/ and $SRC/bin/opencv-java.jar; run get-artifacts to fill artifact/"
