cmake_minimum_required(VERSION 3.22.1)

project("native_components")

# 16KB ELF max-page-size for Android 15+ (all ABIs; critical for armeabi-v7a on NDK r28).
add_link_options(-Wl,-z,max-page-size=16384)

# LibRaw Prebuilt (third_party/libraw pin artifact)
set(LIBRAW_ARTIFACT_DIR ${CMAKE_SOURCE_DIR}/../../../../third_party/libraw/artifact)
set(LIBRAW_ARCHIVE ${LIBRAW_ARTIFACT_DIR}/lib/${ANDROID_ABI}/libraw.a)
if(NOT EXISTS ${LIBRAW_ARCHIVE})
    message(FATAL_ERROR "missing ${LIBRAW_ARCHIVE} (run fetch-deps build libraw)")
endif()
add_library(libraw_static STATIC IMPORTED)
set_target_properties(libraw_static PROPERTIES
    IMPORTED_LOCATION ${LIBRAW_ARCHIVE}
    INTERFACE_INCLUDE_DIRECTORIES ${LIBRAW_ARTIFACT_DIR}/include
)

# Prebuilts: OpenCV and Paddle under their pin artifact dirs
# (the pin artifact dirs; Gradle packages them from there too). Always set IMPORTED_SONAME so consumers get a
# basename DT_NEEDED. Thin x86 libpaddle_lite_jni.so historically had *no*
# ELF SONAME; without this, lld embeds the host absolute IMPORTED_LOCATION
# and the APK fails dlopen on device:
#   UnsatisfiedLinkError: library "/home/.../libpaddle_lite_jni.so" not found
# → NativeImageUtils class load fails → every multi-scale cell is ingest_fail
# in ~1 minute (looks like an impossibly fast "done" run).
set(OPENCV_JNI_DIR ${CMAKE_SOURCE_DIR}/../../../../third_party/opencv/artifact/jni/${ANDROID_ABI})
if(NOT EXISTS ${OPENCV_JNI_DIR}/libopencv_java4.so)
    message(FATAL_ERROR "missing ${OPENCV_JNI_DIR}/libopencv_java4.so (run fetch-deps build opencv)")
endif()

set(PADDLE_JNI_DIR ${CMAKE_SOURCE_DIR}/../../../../third_party/paddle/artifact/jni/${ANDROID_ABI})
foreach(_pso libpaddle_lite_jni.so libpaddle_light_api_shared.so)
    if(NOT EXISTS ${PADDLE_JNI_DIR}/${_pso})
        message(FATAL_ERROR "missing ${PADDLE_JNI_DIR}/${_pso} (run fetch-deps build paddle)")
    endif()
endforeach()

# IMPORTED_NO_SONAME + -L: link with -lname so DT_NEEDED is the basename even
# when the prebuilt ELF has no SONAME (x86 thin jni). IMPORTED_SONAME alone is
# not enough for lld when the input .so lacks DT_SONAME.
add_library(opencv_java4 SHARED IMPORTED)
set_target_properties(opencv_java4 PROPERTIES
    IMPORTED_LOCATION ${OPENCV_JNI_DIR}/libopencv_java4.so
    IMPORTED_SONAME "libopencv_java4.so"
    IMPORTED_NO_SONAME TRUE
)

add_library(paddle_lite_jni SHARED IMPORTED)
set_target_properties(paddle_lite_jni PROPERTIES
    IMPORTED_LOCATION ${PADDLE_JNI_DIR}/libpaddle_lite_jni.so
    IMPORTED_SONAME "libpaddle_lite_jni.so"
    IMPORTED_NO_SONAME TRUE
)

# x86 split: thin jni + fat light_api_shared. Every ABI ships light_api_shared.
add_library(paddle_light_api_shared SHARED IMPORTED)
set_target_properties(paddle_light_api_shared PROPERTIES
    IMPORTED_LOCATION ${PADDLE_JNI_DIR}/libpaddle_light_api_shared.so
    IMPORTED_SONAME "libpaddle_light_api_shared.so"
    IMPORTED_NO_SONAME TRUE
)
set(PADDLE_EXTRA_LIBS paddle_light_api_shared)

# 1. buffer_set library (Isolated memory management)
add_library(buffer_set SHARED BufferSet.cpp)
target_link_directories(buffer_set PRIVATE ${OPENCV_JNI_DIR} ${PADDLE_JNI_DIR})
target_link_libraries(buffer_set jnigraphics log opencv_java4)

# 2. native_ocr library (OpenCV dependent, uses c++_shared)
add_library(native_ocr SHARED NativeImageUtils.cpp ExpRotGmm.cpp QfRotGmm.cpp VeJni.cpp DngDevelop.cpp)
target_link_directories(native_ocr PRIVATE ${OPENCV_JNI_DIR} ${PADDLE_JNI_DIR})
target_link_libraries(native_ocr
    jnigraphics
    log
    z
    opencv_java4
    paddle_lite_jni
    ${PADDLE_EXTRA_LIBS}
    libraw_static
)

# Include directories
include_directories(include)

# Per-ABI OCR models (.nb via .incbin). Not packaged as assets.
# VE_EMBED_EXP_DET is passed only by the qa build type.
if(NOT DEFINED VE_EMBED_EXP_DET)
    set(VE_EMBED_EXP_DET OFF)
endif()
if(VE_EMBED_EXP_DET)
    target_compile_definitions(native_ocr PRIVATE VE_EMBED_EXP_DET=1)
    add_library(native_ocr_qa SHARED ContentExpandNative.cpp NativeImageUtilsQa.cpp DngDevelop.cpp)
    target_link_directories(native_ocr_qa PRIVATE ${OPENCV_JNI_DIR} ${PADDLE_JNI_DIR})
    target_link_options(native_ocr_qa PRIVATE
        -Wl,--wrap=malloc
        -Wl,--wrap=calloc
        -Wl,--wrap=realloc
    )
    target_link_libraries(native_ocr_qa
        jnigraphics
        log
        z
        opencv_java4
        paddle_lite_jni
        ${PADDLE_EXTRA_LIBS}
        libraw_static
    )
endif()
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(_pm_flavor arm64)
    set(_pm_arch armv8)
    set(_pm_prod prod_u8fp16)
elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
    set(_pm_flavor armv7)
    set(_pm_arch armv7)
    set(_pm_prod prod_u8fp32_u8)
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(_pm_flavor x86_64)
    set(_pm_arch x86_64)
    set(_pm_prod prod_u8fp32_u8)
else()
    message(FATAL_ERROR "libpaddle_models: unsupported ABI ${ANDROID_ABI}")
endif()
# debug, release, and Play embed the pin pair on every ABI, including armv7.
# Keys stay paddle/exp_models/{det,rec}/<id>_<arch>.nb. Bytes are the pin
# files under third_party/paddle-models/artifact/app/<arch>/. A missing pin
# file fails the build. There is no rec_v3 fallback on the default load.
# qa (VE_EMBED_EXP_DET) also embeds pin det + rec_v3 on every ABI, plus the
# experiment list where the file exists. The two production keys are the pin
# files once; the experiment append does not add them again.
set(_pm_root ${CMAKE_SOURCE_DIR}/../../${_pm_flavor}/paddle-models)
set(_pm_app ${CMAKE_SOURCE_DIR}/../../../../third_party/paddle-models/artifact/app/${_pm_arch})
set(_pm_tiny "${_pm_app}/PP-OCRv6_tiny_det_${_pm_arch}.nb")
set(_pm_v5 "${_pm_app}/en_PP-OCRv5_mobile_rec_${_pm_arch}.nb")
set(_pm_entries
    "paddle/exp_models/det/PP-OCRv6_tiny_det_${_pm_arch}.nb|${_pm_tiny}"
    "paddle/exp_models/rec/en_PP-OCRv5_mobile_rec_${_pm_arch}.nb|${_pm_v5}"
)
if(VE_EMBED_EXP_DET)
    list(APPEND _pm_entries
        "paddle/${_pm_prod}/det_${_pm_arch}.nb|${_pm_app}/det_${_pm_arch}.nb"
        "paddle/${_pm_prod}/rec_v3_${_pm_arch}.nb|${_pm_app}/rec_v3_${_pm_arch}.nb"
    )
    set(_pm_exp "${_pm_root}/exp_det_ab/product_det_${_pm_arch}.nb")
    if(EXISTS "${_pm_exp}")
        list(APPEND _pm_entries "paddle/exp_det_ab/product_det_${_pm_arch}.nb|${_pm_exp}")
    endif()
    # qa-only experiment columns. A missing file is skipped (armv7 has none).
    # The two production keys are already the pin pair above.
    set(_pm_exp_models
        "det/PP-OCRv5_mobile_det"
        "det/PP-OCRv6_tiny_det"
        "det/PP-OCRv6_small_det"
        "det/PP-OCRv6_medium_det"
        "rec/en_PP-OCRv5_mobile_rec"
        "rec/en_PP-OCRv5_server_rec"
        "rec/PP-OCRv6_tiny_rec"
        "rec/PP-OCRv6_small_rec"
        "rec/PP-OCRv6_medium_rec"
    )
    foreach(_base IN LISTS _pm_exp_models)
        if(_base STREQUAL "det/PP-OCRv6_tiny_det" OR _base STREQUAL "rec/en_PP-OCRv5_mobile_rec")
            continue()
        endif()
        set(_pm_one "${_pm_root}/exp_models/${_base}_${_pm_arch}.nb")
        if(EXISTS "${_pm_one}")
            list(APPEND _pm_entries "paddle/exp_models/${_base}_${_pm_arch}.nb|${_pm_one}")
        endif()
    endforeach()
endif()
set(_pm_cpp ${CMAKE_CURRENT_BINARY_DIR}/paddle_models_incbin.cpp)
set(_pm_syms "")
set(_pm_deps "")
set(_pm_table "")
set(_pm_i 0)
if(DEFINED _pm_entries)
foreach(_ent IN LISTS _pm_entries)
    string(REPLACE "|" ";" _parts "${_ent}")
    list(GET _parts 0 _key)
    list(GET _parts 1 _path)
    if(NOT EXISTS "${_path}")
        message(FATAL_ERROR "libpaddle_models missing ${_path}")
    endif()
    list(APPEND _pm_deps "${_path}")
    string(APPEND _pm_syms
        "__asm__(\".section .rodata\\n\"\n"
        "        \".global pm${_pm_i}_start\\n\"\n"
        "        \"pm${_pm_i}_start:\\n\"\n"
        "        \".incbin \\\"${_path}\\\"\\n\"\n"
        "        \".global pm${_pm_i}_end\\n\"\n"
        "        \"pm${_pm_i}_end:\\n\"\n"
        "        \".section .text\\n\");\n"
        "extern \"C\" const char pm${_pm_i}_start[];\n"
        "extern \"C\" const char pm${_pm_i}_end[];\n")
    string(APPEND _pm_table "    {\"${_key}\", pm${_pm_i}_start, pm${_pm_i}_end},\n")
    math(EXPR _pm_i "${_pm_i} + 1")
endforeach()
endif()
# A zero-length array is not valid C++. The pin pair is required on every ABI,
# so this unused row is only reached when no entries were defined.
if(_pm_i EQUAL 0)
    set(_pm_table "    {nullptr, nullptr, nullptr},\n")
    set(_pm_count 0)
else()
    set(_pm_count ${_pm_i})
endif()
file(WRITE "${_pm_cpp}"
"#include <jni.h>\n"
"#include <string.h>\n"
"${_pm_syms}\n"
"struct PmEntry { const char* key; const char* start; const char* end; };\n"
"static const unsigned PM_COUNT = ${_pm_count};\n"
"static const PmEntry PM_ENTRIES[] = {\n"
"${_pm_table}"
"};\n"
"extern \"C\" JNIEXPORT jbyteArray JNICALL\n"
"Java_com_davidlang_vehicleexpensesautomated_ui_util_NativePaddleEngine_modelBlob(\n"
"    JNIEnv* env, jclass, jstring jkey) {\n"
"  const char* key = env->GetStringUTFChars(jkey, nullptr);\n"
"  const PmEntry* hit = nullptr;\n"
"  for (unsigned i = 0; i < PM_COUNT; ++i) {\n"
"    if (PM_ENTRIES[i].key != nullptr && strcmp(PM_ENTRIES[i].key, key) == 0) { hit = &PM_ENTRIES[i]; break; }\n"
"  }\n"
"  env->ReleaseStringUTFChars(jkey, key);\n"
"  if (!hit) return nullptr;\n"
"  const jsize n = static_cast<jsize>(hit->end - hit->start);\n"
"  jbyteArray arr = env->NewByteArray(n);\n"
"  if (!arr) return nullptr;\n"
"  env->SetByteArrayRegion(arr, 0, n, reinterpret_cast<const jbyte*>(hit->start));\n"
"  return arr;\n"
"}\n")
# .incbin is invisible to the compiler's dependency scan: re-embed when a .nb changes.
set_source_files_properties("${_pm_cpp}" PROPERTIES OBJECT_DEPENDS "${_pm_deps}")
add_library(paddle_models SHARED "${_pm_cpp}")
target_link_libraries(paddle_models log)
