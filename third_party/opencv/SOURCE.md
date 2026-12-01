# OpenCV pin

| | |
|--|--|
| **Fork** | `https://github.com/davidelang/opencv.git` |
| **Branch** | `ve-4.10.0` |
| **Commit** | `738353afee48256e55ccf94175760beedb9837c8` |
| **Upstream Base** | `opencv/opencv` **4.10.0** = `71d3237a093b60a27601c20e9ee6c3e52154e8b1` |
| **build_time** | `tens_of_minutes` (all 3 ABIs) |
| **reproducible** | `false` (typical native toolchain variance) |
| **Products** | `artifact/jni/{arm64-v8a,armeabi-v7a,x86_64}/libopencv_java4.so`<br>`artifact/opencv-java.jar` |

## Reproduce

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export ANDROID_HOME=$HOME/Android/Sdk
./third_party/fetch-deps ro opencv
./third_party/fetch-deps build opencv
```

Optional: `GIT_HOME=/path/to/git` with a clone of OpenCV speeds materialize (worktree/objects).

## Build layout (under materialized `src/`)

OpenCV uses **out-of-source** CMake:

- `src/build/<abi>/` — CMake binary dir  
- `src/build/java_classes/` — compiled Java classes  
- `src/bin/<abi>/libopencv_java4.so` — native shared library (16KB aligned)  
- `src/bin/opencv-java.jar` — source-built Java library  
- `artifact/jni/<abi>/…` — stable pin (via get-artifacts)  
- `artifact/opencv-java.jar` — stable pin (via get-artifacts)

## Consumer wiring (single source of truth)

`artifact/` is the single source of truth for Gradle and CMake:
- Gradle adds `third_party/opencv/artifact/jni` to `sourceSets.main.jniLibs.srcDirs`.
- Gradle adds `third_party/opencv/artifact/opencv-java.jar` to `dependencies`.
- CMake links `third_party/opencv/artifact/jni/${ANDROID_ABI}/libopencv_java4.so`.
No copies or prebuilts live under `app/libs` or `app/src/main/jniLibs`.

## Optimizations (script)

- ABIs: `arm64-v8a`, `armeabi-v7a`, `x86_64`  
- Modules: core, imgproc, imgcodecs, java only  
- 16KB: `-Wl,-z,max-page-size=16384` verified with `readelf -lW` (`0x4000` alignment)  
- C flags: arm64 `-O3`; x86_64 `-O2 -mno-avx512f`; armeabi-v7a `-O2`  
- strip unneeded symbols  
- Many WITH_*=OFF (CUDA, IPP, TIFF, …)  
- Source-built `opencv-java.jar` compiled against `android.jar` with Java 8 bytecode compatibility.

## Patches

Patches live directly on `https://github.com/davidelang/opencv.git` branch `ve-4.10.0` (commit `738353afee48256e55ccf94175760beedb9837c8` skips `android_sdk` when `BUILD_ANDROID_PROJECTS=OFF`). `patches/` is empty.
