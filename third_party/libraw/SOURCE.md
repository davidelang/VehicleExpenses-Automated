# LibRaw pin

| | |
|---|---|
| **Upstream** | `LibRaw/LibRaw` via `davidelang/LibRaw` @ `cf02d66eb5c19d4e46df7aee0582e47a4918509a` (`0.22.3`) |
| **Profile** | C++ static library (`libraw.a`) + public headers |
| **License** | GNU LGPL-2.1 / CDDL-1.0 |
| **build_time** | `minutes` |
| **reproducible** | `false` |
| **Products** | `artifact/lib/{arm64-v8a,armeabi-v7a,x86_64}/libraw.a`, `artifact/include/libraw/*.h` |

## Reproduce

```bash
./third_party/fetch-deps ro libraw
./third_party/fetch-deps build libraw
```

Optional host clone: `~/git/libraw` (tag `0.22.3`).

## Build configuration

- Built using host Android NDK CMake toolchain (`scripts/CMakeLists.txt`).
- Targets: `arm64-v8a`, `armeabi-v7a`, `x86_64`.
- Flags: `-DLIBRAW_NOTHREADS -DLIBRAW_NODISPLAY`, `c++_shared` STL, `android-26` min API, `-O2 -ffunction-sections -fdata-sections`, 16KB page size support (`-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`).
- Public headers: 7 headers copied from `libraw/` (`libraw.h`, `libraw_alloc.h`, `libraw_const.h`, `libraw_datastream.h`, `libraw_internal.h`, `libraw_types.h`, `libraw_version.h`).

## RO build hygiene

- `fetch-deps ro libraw` keeps pin sources read-only.
- `./build` only unlocks and creates `$SRC/build` and `$SRC/bin`.
- Conforms to `libpin` mode=src Landlock/bwrap containment (no writes outside `src/`, no writes in `/tmp`).
