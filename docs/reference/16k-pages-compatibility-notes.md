# Reference Notes: 16KB Page Size Compatibility

This document lists the compatibility issues, build configurations, and JNI/memory architecture risks identified during the 16KB page size research. 

---

## 1. Summary of 16KB Page Size Support
Android 15+ (API 35+) devices and emulators running on 16KB memory page kernels require all native shared libraries (`.so` files) to have their ELF load segments aligned to a 16KB boundary (`0x4000`). If any native library inside the APK has a 4KB segment alignment (`0x1000`), the operating system will fail to load it, triggering an `UnsatisfiedLinkError` and causing the application to crash.

To achieve 16KB page size compatibility, the build process must satisfy two core requirements:
1. **Compilation:** Libraries must be compiled using Android NDK r27+ or r28+ (which default to 16KB ELF alignment) or linked explicitly with the linker flag `-Wl,-z,max-page-size=16384`.
2. **Packaging:** Legacy packaging must be disabled (`useLegacyPackaging = false` in `build.gradle`) to store native libraries uncompressed, allowing the Android Gradle Plugin (AGP 8.5.1+) or `zipalign` tool to pack and align them correctly.

### App status
* **`app/build.gradle.kts`:** `useLegacyPackaging = false`; CMake arg `ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`.
* **`app/src/main/cpp/CMakeLists.txt`:** `add_link_options(-Wl,-z,max-page-size=16384)` for app natives (all ABIs).
* **64-bit (what Android/Play require):** every shipping `arm64-v8a` and `x86_64` `.so` has ELF LOAD align **0x4000** (OpenCV, paddle light and jni, rclone `libgojni`, app natives, NDK `libc++_shared`, AndroidX). Flavor APKs pass `zipalign -c -P 16`.
* **armeabi-v7a is 32-bit:** Android/Play require 16KB only for 64-bit libraries, so 4KB alignment is fine. OpenCV armv7 and the app natives are **0x4000**. paddle-lite armv7 (`libpaddle_light_api_shared.so`, `libpaddle_lite_jni.so`) and NDK `libc++_shared` armv7 remain **0x1000**.

---

## 2. Dependency Limitations & Upstream Status

### OpenCV Android SDK — **must pin-build** (not an upgrade)
* **Official Prebuilts:** Maven Central / GitHub releases (through 5.x) still ship **4KB** LOAD alignment. Version bumps alone do not fix this.
* **Resolution:** Pin-build from source (`third_party/opencv`, NDK r28c, `-Wl,-z,max-page-size=16384`). The app uses fat `libopencv_java4.so` from `third_party/opencv/artifact/jni` for **arm64-v8a, armeabi-v7a, and x86_64**, all LOAD align **0x4000**.

### CameraX — **upgrade** (not like OpenCV)
* **Not** a rebuild-from-source problem. Google ships CameraX AARs with natives; Jetpack rebuilds them regularly.
* **Resolution:** Use CameraX **≥ 1.4** (community-confirmed for `libimage_processing_util_jni`); app targets **1.6.1** stable. Do not fork CameraX.

### ML Kit text-recognition — **removed from app**
* The Gradle dependency and bundled OCR pipeline are gone; production and experiments use Paddle. Landmark JSON still uses the string key `"ML Kit"`. See `docs/obsolete/DROP_MLKIT.md`.

### Go-based Rclone (`librclone.aar` / photo pin)
* **Build System:** `third_party/rclone/` (`libpin.toml`, `scripts/build-photo-aar.sh`, Docker).
* **Resolution:** `CGO_LDFLAGS=-Wl,-z,max-page-size=16384` before `gomobile bind` — all product ABIs **0x4000** (`jni/<abi>/libgojni.so` in `librclone.aar`).

### Paddle Lite
* arm64-v8a and x86_64 `libpaddle_light_api_shared.so` and `libpaddle_lite_jni.so` are **0x4000**.
* armeabi-v7a light and jni SOs are **0x1000**. That is fine: armeabi-v7a is 32-bit, and Android/Play require 16KB only for 64-bit libraries. `third_party/paddle/SOURCE.md` documents 16KB for arm64 and x86_64 only.

### libc++_shared
* **Do not** hand-copy into `jniLibs`. With `ANDROID_STL=c++_shared`, AGP packages the NDK STL per ABI (NDK r28c: arm64/x86_64 are 16KB; armv7 NDK STL is still 4KB — acceptable because Play’s 16KB rule is 64-bit only).

### ABI Compatibility
* Product ABIs: `arm64-v8a`, `armeabi-v7a`, `x86_64`. Pin-built OpenCV is 16KB-aligned on all three.

---

## 3. Low-Level JNI & Memory Architecture Risks
Our `BufferSet` library performs direct native-heap manipulation and JNI calls that are highly version-sensitive. Upgrading OpenCV (e.g. from 4.10.0 to 5.x) carries high risks of memory instability:

### JNI Reflection (`nativeDisarmMat`)
To prevent the JVM finalizer from double-deleting our custom memory buffers owned by C++ `BufferSetHandle`, our JNI library accesses private fields inside OpenCV Java's wrapper class:
```cpp
jfieldID nativeObjField = env->GetFieldID(matClass, "nativeObj", "J");
if (nativeObjField != nullptr) env->SetLongField(matObj, nativeObjField, 0);
```
* **Risk:** If OpenCV 5.x refactors this class (e.g. renaming the private field `nativeObj` or encapsulating the pointer), the JNI reflection will return `NULL`. This will silently fail to clear the field, causing JVM finalizers to double-free C++ heap addresses, resulting in catastrophic SegFaults.

### Direct `Mat` Structure Casting
Our C++ crop slices are bound by casting the `nativeObj` address to a C++ pointer:
```cpp
cv::Mat& cropMat = *(cv::Mat*)cropMatPtr;
```
* **Risk:** This compiler cast expects the memory layout of the `cv::Mat` struct inside our JNI code to match *exactly* with the structure inside `libopencv_java.so`. If the structural alignment or size of `cv::Mat` changes across versions, casting it will cause our code to read garbage offsets, leading to silent memory corruption and crashes.

---

## 4. Re-evaluation Plan
When revisiting this requirement in the future, check if:
1. OpenCV officially publishes 16KB-aligned Android artifacts on Maven Central under the `org.opencv` group.
2. The low-level JNI field naming of `nativeObj` remains stable, or if `nativeDisarmMat` needs to be rewritten to interface with the new wrapper design.
3. CMake targets inside `app/src/main/cpp/CMakeLists.txt` are fully compatible with C++17 compilers (mandated by newer OpenCV editions).
