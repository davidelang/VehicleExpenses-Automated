# rclone pin

| | |
|--|--|
| **Upstream** | `davidelang/rclone` @ `d0a70a2bcdce2e15ab737f7eaa631e5d937a4538` (`ve-photo`, based on `v1.76.0`) |
| **Profile** | **Committed fork branch + host build** — host Go/NDK/gomobile bind (scripts/); curated backend list committed on `ve-photo` branch |
| **build_time** | `minutes` (host Go + NDK + gomobile bind) |
| **reproducible** | `false` |
| **Product** | `artifact/librclone.aar` (photo-curated backends) |

## Reproduce

```bash
# Host build mode (default, F-Droid single-VM compatible):
./third_party/fetch-deps ro rclone
./third_party/fetch-deps build rclone

# Optional Docker build mode:
RCLONE_BUILD_MODE=docker ./third_party/fetch-deps build rclone
```

Optional: `GIT_HOME=~/git` with **`~/git/rclone`** (`davidelang/rclone`) speeds materialize.

## Host layout

| Path | Role |
|------|------|
| `~/git/rclone` | Fork clone (object store); checkout at pin SHA via fetch-deps |
| `third_party/rclone/src/` | Materialized pin tree (gitignored; RO after `ro`) |
| `third_party/rclone/scripts/` | Host build script + optional Dockerfile |
| `third_party/rclone/artifact/librclone.aar` | What the app links |

## Wrapper and Curated Backend List

Upstream `librclone/gomobile` imports **all** backends. VE ships a **photo-curated** set (Drive, OneDrive, S3, WebDAV, SFTP, …) and **compile-outs** local/memory/http/etc. (see `RcloneProviderCatalog.COMPILED_OUT_TYPES` in the app).

In accordance with `docs/specs/THIRD_PARTY_PIN_BUILDS.md`, this curation is committed directly to the `ve-photo` branch on `https://github.com/davidelang/rclone.git` (based on `v1.76.0`), eliminating build-time source patching.

Build features:

- Host-native build as default (`RCLONE_BUILD_MODE=host`) using host Go and Android NDK, compatible with F-Droid.
- Pinned `golang.org/x/mobile` revision (`47699113848a04683c3cfbb7d60fec5e30bff5f1`) for reproducible toolchain dependencies.
- Build scratch and caches strictly confined to `src/build/` (`GOPATH`, `GOCACHE`, `GOTMPDIR`, `HOME`).
- `CGO_LDFLAGS=-Wl,-z,max-page-size=16384` for Android 15+ 16KB ELF page alignment.
- Targets: `android/arm`, `android/arm64`, `android/amd64` (armeabi-v7a + arm64-v8a + x86_64).
- In-memory ELF alignment verification after build confirming all three ABIs have `p_align >= 0x4000`.

## Layout under `src/` after build

- `src/` — clean git tree @ pin (RO after `fetch-deps ro`)
- `src/build/out/librclone_photo.aar` — product before collection  
  (**not** `src/bin/` — that path is upstream rclone helper scripts)
- `artifact/librclone.aar` — stable pin (via `get-artifacts`)

## Scripts

| Path | Role |
|------|------|
| `build` | Host entry: runs host gomobile bind (or Docker container) |
| `scripts/Dockerfile` | Optional Docker image (Go 1.26 + NDK r28 + pinned gomobile) |
| `scripts/build-photo-aar.sh` | Validation + `gomobile bind` + 16KB verification |
