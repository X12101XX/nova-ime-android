cmake_minimum_required(VERSION 3.22.1)
project(nova_lm_jni LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# CRITICAL: Even in Android Debug APK builds, ggml C/C++ kernels MUST compile at -O3 -DNDEBUG,
# otherwise 12-layer GPT-2 runs 30-50x slower!
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -O3 -DNDEBUG")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -O3 -DNDEBUG")
set(CMAKE_C_FLAGS_DEBUG "-O3 -DNDEBUG")
set(CMAKE_CXX_FLAGS_DEBUG "-O3 -DNDEBUG")

# Android 15 / 16 16 KB page-size alignment for every shared library produced here
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -Wl,-z,max-page-size=16384")

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
# Build baseline ggml with portable ARMv8.0-a (zero SIGILL on Cortex-A53 / ARMv8.0 / 8.1 devices!)
set(GGML_CPU_ARM_ARCH "armv8-a" CACHE STRING "" FORCE)
# Desktop Nova builds with GGML_LLAMAFILE=ON. Its NEON (baseline) and dotprod/fp16
# (ARMv8.2+ library) tinyBLAS GEMM kernels are the main reason Transformer matmuls are
# fast on phones; disabling it leaves only the generic ggml matmul path.
set(GGML_LLAMAFILE ON CACHE BOOL "" FORCE)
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

find_library(log-lib log)

# 1. Baseline ARMv8.0 JNI library (100% compatible with all arm64-v8a Android devices, minSdk 26+)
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
    -march=armv8-a
    -fexceptions
    -frtti
)

target_link_options(nova_lm_jni PRIVATE
    "-Wl,-z,max-page-size=16384"
)

target_link_libraries(nova_lm_jni PRIVATE
    ggml::ggml
    ${log-lib}
)

# 2. High-performance ARMv8.2+ dotprod/fp16 JNI variant (loaded at runtime ONLY when CPU reports asimddp + fp16)
get_target_property(GGML_CPU_SRCS ggml-cpu SOURCES)
get_target_property(GGML_CPU_INCS ggml-cpu INCLUDE_DIRECTORIES)
get_target_property(GGML_CPU_DEFS ggml-cpu COMPILE_DEFINITIONS)
get_target_property(GGML_CPU_SRC_DIR ggml-cpu SOURCE_DIR)

set(GGML_CPU_DOTPROD_SRCS "")
foreach(src IN LISTS GGML_CPU_SRCS)
    if(src MATCHES "^\\$<" OR IS_ABSOLUTE "${src}")
        list(APPEND GGML_CPU_DOTPROD_SRCS "${src}")
    else()
        list(APPEND GGML_CPU_DOTPROD_SRCS "${GGML_CPU_SRC_DIR}/${src}")
    endif()
endforeach()

add_library(ggml-cpu-dotprod STATIC ${GGML_CPU_DOTPROD_SRCS})
target_include_directories(ggml-cpu-dotprod PRIVATE
    ${GGML_CPU_INCS}
    "${GGML_DIR}/include"
    "${GGML_DIR}/src"
    "${GGML_DIR}/src/ggml-cpu"
)
if(GGML_CPU_DEFS)
    target_compile_definitions(ggml-cpu-dotprod PRIVATE ${GGML_CPU_DEFS})
endif()
target_compile_definitions(ggml-cpu-dotprod PRIVATE _GNU_SOURCE)
target_compile_options(ggml-cpu-dotprod PRIVATE
    -O3
    -DNDEBUG
    -march=armv8.2-a+dotprod+fp16
)

get_target_property(GGML_REG_SRCS ggml SOURCES)
get_target_property(GGML_REG_INCS ggml INCLUDE_DIRECTORIES)
get_target_property(GGML_REG_DEFS ggml COMPILE_DEFINITIONS)
get_target_property(GGML_REG_SRC_DIR ggml SOURCE_DIR)

set(GGML_DOTPROD_REG_SRCS "")
foreach(src IN LISTS GGML_REG_SRCS)
    if(src MATCHES "^\\$<" OR IS_ABSOLUTE "${src}")
        list(APPEND GGML_DOTPROD_REG_SRCS "${src}")
    else()
        list(APPEND GGML_DOTPROD_REG_SRCS "${GGML_REG_SRC_DIR}/${src}")
    endif()
endforeach()

add_library(ggml-dotprod STATIC ${GGML_DOTPROD_REG_SRCS})
target_include_directories(ggml-dotprod PUBLIC
    "${GGML_DIR}/include"
    "${GGML_DIR}/src"
)
if(GGML_REG_INCS)
    target_include_directories(ggml-dotprod PRIVATE ${GGML_REG_INCS})
endif()
if(GGML_REG_DEFS)
    target_compile_definitions(ggml-dotprod PUBLIC ${GGML_REG_DEFS})
endif()
target_compile_definitions(ggml-dotprod PRIVATE _GNU_SOURCE)
target_link_libraries(ggml-dotprod PUBLIC
    ggml-base
    ggml-cpu-dotprod
)

add_library(nova_lm_jni_dotprod SHARED
    nova_lm_jni.cpp
)

target_include_directories(nova_lm_jni_dotprod PRIVATE
    "${NOVA_LM_DIR}"
    "${GGML_DIR}/include"
)

target_compile_definitions(nova_lm_jni_dotprod PRIVATE
    NOVA_EMBEDDED_GGML
)

target_compile_options(nova_lm_jni_dotprod PRIVATE
    -O3
    -DNDEBUG
    -march=armv8.2-a+dotprod+fp16
    -fexceptions
    -frtti
)

target_link_options(nova_lm_jni_dotprod PRIVATE
    "-Wl,-z,max-page-size=16384"
)

target_link_libraries(nova_lm_jni_dotprod PRIVATE
    ggml-dotprod
    ${log-lib}
)
