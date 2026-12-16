#!/usr/bin/env bash
# Builds a host-JVM copy of the Android Nova TreeLM JNI bridge for the optional
# HostNeuralBenchmarkTest (real gpt2.gguf replay without an Android device).
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GGML_DIR="${ROOT_DIR}/third_party/ggml"
APP_CPP_DIR="${ROOT_DIR}/app/src/main/cpp"
BUILD_DIR="${ROOT_DIR}/build/host-benchmark"
SRC_DIR="${BUILD_DIR}/src"

if [[ ! -f "${GGML_DIR}/CMakeLists.txt" ]]; then
  echo "ggml is missing. Run ./scripts/prepare_deps.sh first." >&2
  exit 1
fi

mkdir -p "${SRC_DIR}/include/android"

cat > "${SRC_DIR}/include/android/log.h" <<'LOG_H'
#pragma once
#include <cstdio>
#include <cstdarg>
enum {
    ANDROID_LOG_UNKNOWN = 0,
    ANDROID_LOG_DEFAULT = 1,
    ANDROID_LOG_VERBOSE = 2,
    ANDROID_LOG_DEBUG = 3,
    ANDROID_LOG_INFO = 4,
    ANDROID_LOG_WARN = 5,
    ANDROID_LOG_ERROR = 6,
    ANDROID_LOG_FATAL = 7,
    ANDROID_LOG_SILENT = 8
};
static inline int __android_log_print(int prio, const char *tag, const char *fmt, ...) {
    if (prio < ANDROID_LOG_INFO) return 0;
    va_list ap;
    va_start(ap, fmt);
    std::fprintf(stderr, "[%s] ", tag ? tag : "nova");
    int r = std::vfprintf(stderr, fmt, ap);
    std::fprintf(stderr, "\n");
    va_end(ap);
    return r;
}
LOG_H

cat > "${SRC_DIR}/renamed_jni.cpp" <<WRAPPER
#define Java_com_novaime_android_engine_NativeNeuralLm_nativeLoad Java_com_novaime_android_engine_HostNativeNeuralLm_nativeLoad
#define Java_com_novaime_android_engine_NativeNeuralLm_nativeIsBpeV3 Java_com_novaime_android_engine_HostNativeNeuralLm_nativeIsBpeV3
#define Java_com_novaime_android_engine_NativeNeuralLm_nativeBeamDecode Java_com_novaime_android_engine_HostNativeNeuralLm_nativeBeamDecode
#define Java_com_novaime_android_engine_NativeNeuralLm_nativeBeamDecodeWithCandidates Java_com_novaime_android_engine_HostNativeNeuralLm_nativeBeamDecodeWithCandidates
#define Java_com_novaime_android_engine_NativeNeuralLm_nativeScoreCandidates Java_com_novaime_android_engine_HostNativeNeuralLm_nativeScoreCandidates
#define Java_com_novaime_android_engine_NativeNeuralLm_nativeDestroy Java_com_novaime_android_engine_HostNativeNeuralLm_nativeDestroy
#include "${APP_CPP_DIR}/nova_lm_jni.cpp"
WRAPPER

cat > "${SRC_DIR}/CMakeLists.txt" <<CMAKE
cmake_minimum_required(VERSION 3.22)
project(nova_host_benchmark LANGUAGES C CXX)
set(CMAKE_BUILD_TYPE Release)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE ON CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE ON CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
add_subdirectory("${GGML_DIR}" ggml EXCLUDE_FROM_ALL)
find_package(JNI REQUIRED)
add_library(nova_host_jni SHARED renamed_jni.cpp)
target_include_directories(nova_host_jni PRIVATE
    "${SRC_DIR}/include"
    "${APP_CPP_DIR}/nova_lm"
    "${GGML_DIR}/include"
    \${JNI_INCLUDE_DIRS}
)
target_compile_definitions(nova_host_jni PRIVATE NOVA_EMBEDDED_GGML)
target_compile_options(nova_host_jni PRIVATE -O3 -DNDEBUG)
target_link_libraries(nova_host_jni PRIVATE ggml::ggml)
CMAKE

JOBS="$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"
cmake -S "${SRC_DIR}" -B "${BUILD_DIR}/cmake" -DCMAKE_BUILD_TYPE=Release
cmake --build "${BUILD_DIR}/cmake" --target nova_host_jni -j "${JOBS}"

LIB="$(find "${BUILD_DIR}/cmake" -maxdepth 1 -name 'libnova_host_jni.*' | head -n 1)"
if [[ -z "${LIB}" ]]; then
  echo "Build finished but libnova_host_jni was not found." >&2
  exit 1
fi
echo "Host benchmark library: ${LIB}"
echo "Run: NOVA_HOST_LIB=${LIB} ./gradlew testDebugUnitTest --tests 'com.novaime.android.HostNeuralBenchmarkTest'"
