#!/usr/bin/env bash
# Curated rclone backends for VehicleExpenses photo backup.
# Expects: writable WORKDIR (rclone tree), outputs AAR to OUT_AAR.
# Curated backends are committed directly to branch ve-photo on davidelang/rclone.
#
# Compile-out backends (must NOT appear in gomobile.go — see RcloneProviderCatalog.COMPILED_OUT_TYPES):
#   local, memory, http, doi, imagekit, cloudinary, sharefile, linkbox, googlephotos,
#   hdfs, netstorage, qingstor, swift, filefabric, quatrix, internetarchive
set -euo pipefail

WORKDIR="${WORKDIR:-/workspace/rclone}"
GOMOBILE_GO="librclone/gomobile/gomobile.go"
OUT_AAR="${OUT_AAR:-/output/librclone_photo.aar}"

# Compile-out backend import paths (aligned with RcloneProviderCatalog.COMPILED_OUT_TYPES).
COMPILE_OUT_PATHS=(
    "github.com/rclone/rclone/backend/local"
    "github.com/rclone/rclone/backend/memory"
    "github.com/rclone/rclone/backend/http"
    "github.com/rclone/rclone/backend/doi"
    "github.com/rclone/rclone/backend/imagekit"
    "github.com/rclone/rclone/backend/cloudinary"
    "github.com/rclone/rclone/backend/sharefile"
    "github.com/rclone/rclone/backend/linkbox"
    "github.com/rclone/rclone/backend/googlephotos"
    "github.com/rclone/rclone/backend/hdfs"
    "github.com/rclone/rclone/backend/netstorage"
    "github.com/rclone/rclone/backend/qingstor"
    "github.com/rclone/rclone/backend/swift"
    "github.com/rclone/rclone/backend/filefabric"
    "github.com/rclone/rclone/backend/quatrix"
    "github.com/rclone/rclone/backend/internetarchive"
)

REQUIRED_BACKENDS=(
    "github.com/rclone/rclone/backend/drive"
    "github.com/rclone/rclone/backend/onedrive"
    "github.com/rclone/rclone/backend/s3"
    "github.com/rclone/rclone/backend/webdav"
    "github.com/rclone/rclone/backend/sftp"
)

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." 2>/dev/null && pwd || true)"

if [[ -z "${ANDROID_HOME:-}" ]]; then
    if [[ -n "$REPO_ROOT" && -f "$REPO_ROOT/local.properties" ]]; then
        ANDROID_HOME=$(sed -n -e 's/^[[:space:]]*sdk\.dir[[:space:]]*=[[:space:]]*//p' "$REPO_ROOT/local.properties" | tr -d '\r' | tail -n 1)
    fi
    if [[ -z "${ANDROID_HOME:-}" && -f "$WORKDIR/../../local.properties" ]]; then
        ANDROID_HOME=$(sed -n -e 's/^[[:space:]]*sdk\.dir[[:space:]]*=[[:space:]]*//p' "$WORKDIR/../../local.properties" | tr -d '\r' | tail -n 1)
    fi
    ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
fi

[[ -d "$ANDROID_HOME" ]] || {
    echo "ERROR: ANDROID_HOME does not exist: $ANDROID_HOME" >&2
    exit 1
}

export ANDROID_HOME
export ANDROID_SDK_ROOT="$ANDROID_HOME"

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    if [[ -d "$ANDROID_HOME/ndk" ]]; then
        ANDROID_NDK_HOME=$(ls -d "$ANDROID_HOME/ndk"/* 2>/dev/null | sort -V | tail -n 1 || true)
    fi
fi

[[ -n "${ANDROID_NDK_HOME:-}" && -d "$ANDROID_NDK_HOME" ]] || {
    echo "ERROR: ANDROID_NDK_HOME not found under $ANDROID_HOME/ndk" >&2
    exit 1
}
export ANDROID_NDK_HOME

# 16KB ELF max-page-size for Android 15+ devices (cgo linker)
export CGO_LDFLAGS="${CGO_LDFLAGS:--Wl,-z,max-page-size=16384}"

cd "$WORKDIR"

if [[ ! -f "$GOMOBILE_GO" ]]; then
    echo "ERROR: $GOMOBILE_GO not found under $WORKDIR" >&2
    exit 1
fi

# Pre-build validation (no source patching; curated file lives on ve-photo)
if grep -q 'backend/all' "$GOMOBILE_GO"; then
    echo "ERROR: backend/all is present in $GOMOBILE_GO" >&2
    exit 1
fi

for path in "${COMPILE_OUT_PATHS[@]}"; do
    if grep -q "$path" "$GOMOBILE_GO"; then
        echo "ERROR: compile-out import present in $GOMOBILE_GO: $path" >&2
        exit 1
    fi
done

for req in "${REQUIRED_BACKENDS[@]}"; do
    if ! grep -q "$req" "$GOMOBILE_GO"; then
        echo "ERROR: required curated backend missing in $GOMOBILE_GO: $req" >&2
        exit 1
    fi
done

echo "Validation OK: backend/all absent, 16 compile-outs absent, core backends present"
echo "ANDROID_HOME=$ANDROID_HOME"
echo "ANDROID_NDK_HOME=$ANDROID_NDK_HOME"
echo "CGO_LDFLAGS=$CGO_LDFLAGS"

mkdir -p "$(dirname "$OUT_AAR")"
go mod download
gomobile bind -v \
    -target=android/arm,android/arm64,android/amd64 \
    -androidapi 21 \
    -tags "noselfupdate nmount" \
    -ldflags="-s -w" \
    -trimpath \
    -o "$OUT_AAR" \
    ./librclone/gomobile

if [[ ! -f "$OUT_AAR" ]]; then
    echo "ERROR: gomobile bind failed to produce $OUT_AAR" >&2
    exit 1
fi

echo "Verifying $OUT_AAR (classes.jar, ABIs, and 16KB ELF alignment)..."
python3 - "$OUT_AAR" <<'PY'
import sys, zipfile, struct, io

aar_path = sys.argv[1]
with zipfile.ZipFile(aar_path, "r") as z:
    names = z.namelist()
    assert "classes.jar" in names, "classes.jar missing in AAR"
    with zipfile.ZipFile(io.BytesIO(z.read("classes.jar"))) as cz:
        assert "gomobile/Gomobile.class" in cz.namelist(), "gomobile/Gomobile.class missing in classes.jar"

    expected_abis = ["armeabi-v7a", "arm64-v8a", "x86_64"]
    for abi in expected_abis:
        so_name = f"jni/{abi}/libgojni.so"
        assert so_name in names, f"missing {so_name} in AAR"
        data = z.read(so_name)
        assert data[:4] == b"\x7fELF", f"invalid ELF magic in {so_name}"
        ei_class = data[4]
        endian = "<" if data[5] == 1 else ">"
        pt_loads = []
        if ei_class == 1:  # 32-bit
            e_phoff, = struct.unpack_from(f"{endian}I", data, 28)
            e_phentsize, e_phnum = struct.unpack_from(f"{endian}HH", data, 42)
            for i in range(e_phnum):
                off = e_phoff + i * e_phentsize
                p_type, = struct.unpack_from(f"{endian}I", data, off)
                if p_type == 1:  # PT_LOAD
                    p_align, = struct.unpack_from(f"{endian}I", data, off + 28)
                    pt_loads.append(p_align)
        elif ei_class == 2:  # 64-bit
            e_phoff, = struct.unpack_from(f"{endian}Q", data, 32)
            e_phentsize, e_phnum = struct.unpack_from(f"{endian}HH", data, 54)
            for i in range(e_phnum):
                off = e_phoff + i * e_phentsize
                p_type, = struct.unpack_from(f"{endian}I", data, off)
                if p_type == 1:  # PT_LOAD
                    p_align, = struct.unpack_from(f"{endian}Q", data, off + 48)
                    pt_loads.append(p_align)
        else:
            raise ValueError(f"Unknown EI_CLASS {ei_class} in {so_name}")

        assert pt_loads, f"no PT_LOAD segments found in {so_name}"
        for a in pt_loads:
            assert a >= 0x4000, f"{so_name} PT_LOAD alignment {hex(a)} < 0x4000 (16KB)"
        print(f"Verified {abi}: {len(pt_loads)} PT_LOAD segments all >= 16KB")

print("OK: AAR verified successfully (classes.jar, ABIs, 16KB alignment)")
PY

echo "Built $OUT_AAR ($(du -h "$OUT_AAR" | cut -f1))"
