cmake_minimum_required(VERSION 3.22.1)
project(libraw_pin LANGUAGES CXX)

if(NOT DEFINED LIBRAW_SRC OR NOT EXISTS "${LIBRAW_SRC}/src")
    message(FATAL_ERROR "LIBRAW_SRC must point to materialized libraw src directory containing src/")
endif()

file(GLOB_RECURSE LIBRAW_SOURCES CONFIGURE_DEPENDS "${LIBRAW_SRC}/src/*.cpp")
list(SORT LIBRAW_SOURCES)

if(NOT LIBRAW_SOURCES)
    message(FATAL_ERROR "No C++ sources found under ${LIBRAW_SRC}/src")
endif()

# All 82 .cpp files discovered under src/ are library compilation units in upstream 0.22.3 Makefile.dist.
# Sample binaries and standalone tests are kept in samples/ (outside src/).
add_library(raw STATIC ${LIBRAW_SOURCES})

set_target_properties(raw PROPERTIES
    OUTPUT_NAME raw
    POSITION_INDEPENDENT_CODE ON
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN ON
)

target_compile_definitions(raw PRIVATE LIBRAW_NOTHREADS LIBRAW_NODISPLAY)
target_include_directories(raw PUBLIC "${LIBRAW_SRC}")
target_compile_options(raw PRIVATE -O2 -ffunction-sections -fdata-sections)
