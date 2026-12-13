cmake_minimum_required(VERSION 3.22.1)
project(tinyasr_jni LANGUAGES CXX)

if(NOT DEFINED TINYASR_SOURCE_DIR OR NOT EXISTS "${TINYASR_SOURCE_DIR}/include/tinyasr.h")
    message(FATAL_ERROR "TINYASR_SOURCE_DIR must point to tinyasr at the pinned source revision")
endif()

if(NOT DEFINED TINYASR_STATIC_LIB OR NOT EXISTS "${TINYASR_STATIC_LIB}")
    message(FATAL_ERROR "TINYASR_STATIC_LIB must point to the cross-compiled libtinyasr.a")
endif()

add_library(tinyasr STATIC IMPORTED)
set_target_properties(tinyasr PROPERTIES
    IMPORTED_LOCATION "${TINYASR_STATIC_LIB}"
)

add_library(tinyasr_jni SHARED tinyasr_jni.cpp)
set_target_properties(tinyasr_jni PROPERTIES
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN ON
)
target_compile_features(tinyasr_jni PRIVATE cxx_std_20)
target_include_directories(tinyasr_jni PRIVATE "${TINYASR_SOURCE_DIR}/include")
target_link_libraries(tinyasr_jni PRIVATE tinyasr log m dl)
# 16 KB page alignment for Android 15+ devices, and no needless re-export of the Rust archive symbols.
target_link_options(tinyasr_jni PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,--exclude-libs,ALL"
)
