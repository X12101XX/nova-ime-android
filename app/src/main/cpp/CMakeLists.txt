cmake_minimum_required(VERSION 3.22.1)
project(nova_lm_jni LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# CRITICAL: Even in Android Debug APK builds, ggml C/C++ kernels MUST compile at -O3 -DNDEBUG
# with ARMv8.2-a dotprod + fp16 SIMD, otherwise 12-layer GPT-2 runs 30-50x slower!
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -O3 -DNDEBUG")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -O3 -DNDEBUG")
set(CMAKE_C_FLAGS_DEBUG "-O3 -DNDEBUG")
set(CMAKE_CXX_FLAGS_DEBUG "-O3 -DNDEBUG")

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)

set(NOVA_LM_DIR "${CMAKE_CURRENT_LIST_DIR}/nova_lm")
set(GGML_DIR "${CMAKE_CURRENT_LIST_DIR}/../../../../third_party/ggml")
if(NOT EXISTS "${GGML_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "ggml not found at ${GGML_DIR}. Run ./scripts/prepare_deps.sh first.")
endif()

add_subdirectory("${GGML_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/ggml" EXCLUDE_FROM_ALL)

add_library(nova_lm_jni SHARED
    nova_lm_jni.cpp
)

target_include_directories(nova_lm_jni PRIVATE
    "${NOVA_LM_DIR}"
    "${GGML_DIR}/include"
)

target_compile_definitions(nova_lm_jni PRIVATE
    NOVA_EMBEDDED_GGML
)

target_compile_options(nova_lm_jni PRIVATE
    -O3
    -DNDEBUG
    -march=armv8.2-a+dotprod+fp16
    -fexceptions
    -frtti
)

find_library(log-lib log)

target_link_libraries(nova_lm_jni PRIVATE
    ggml::ggml
    ${log-lib}
)
