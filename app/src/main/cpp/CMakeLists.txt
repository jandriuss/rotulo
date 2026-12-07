# Motor de voz nativo (whisper.cpp) para Rótulo.
# El código de whisper.cpp se descarga en whisper.cpp/ (lo hace .github/workflows/build-apk.yml):
#   git clone --depth 1 --branch v1.9.6 https://github.com/ggml-org/whisper.cpp app/src/main/cpp/whisper.cpp
cmake_minimum_required(VERSION 3.22.1)

# Siempre optimizado, aunque el APK sea de depuración: sin -O3 la IA sería decenas de veces más lenta
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
project(rotulo_whisper C CXX)
set(CMAKE_CXX_STANDARD 17)

set(WHISPER_LIB_DIR ${CMAKE_SOURCE_DIR}/whisper.cpp)
if(NOT EXISTS ${WHISPER_LIB_DIR}/src/whisper.cpp)
    message(FATAL_ERROR "Falta whisper.cpp en ${WHISPER_LIB_DIR}")
endif()
file(READ "${WHISPER_LIB_DIR}/CMakeLists.txt" MAIN_CMAKE_CONTENT)
string(REGEX MATCH "project\\(\"whisper\\.cpp\" VERSION ([0-9]+\\.[0-9]+\\.[0-9]+)\\)" VERSION_MATCH "${MAIN_CMAKE_CONTENT}")
set(WHISPER_VERSION "${CMAKE_MATCH_1}")

# ggml (el motor de cálculo). En 64 bits se usan las instrucciones de ARMv8.2 (dotprod + fp16), que tienen
# casi todos los celulares desde 2018; Kotlin comprueba /proc/cpuinfo antes de cargar la librería.
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
if(${ANDROID_ABI} STREQUAL "arm64-v8a")
    set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
endif()
add_subdirectory(${WHISPER_LIB_DIR}/ggml ggml)

set(SOURCE_FILES ${WHISPER_LIB_DIR}/src/whisper.cpp ${CMAKE_SOURCE_DIR}/rotulo_whisper.c)
if(EXISTS ${WHISPER_LIB_DIR}/src/aneforge/whisper-aneforge.cpp)
    list(APPEND SOURCE_FILES ${WHISPER_LIB_DIR}/src/aneforge/whisper-aneforge.cpp)
endif()
add_library(rotulo_whisper SHARED ${SOURCE_FILES})
target_compile_definitions(rotulo_whisper PRIVATE GGML_USE_CPU WHISPER_VERSION="${WHISPER_VERSION}")
if(${ANDROID_ABI} STREQUAL "arm64-v8a")
    target_compile_options(rotulo_whisper PRIVATE -march=armv8.2-a+dotprod+fp16)
endif()
target_compile_options(rotulo_whisper PRIVATE -O3 -ffunction-sections -fdata-sections)
target_link_options(rotulo_whisper PRIVATE -Wl,--gc-sections)
target_include_directories(rotulo_whisper PRIVATE
    ${WHISPER_LIB_DIR} ${WHISPER_LIB_DIR}/src ${WHISPER_LIB_DIR}/include
    ${WHISPER_LIB_DIR}/ggml/include ${WHISPER_LIB_DIR}/ggml/src)
find_library(LOG_LIB log)
target_link_libraries(rotulo_whisper ggml ${LOG_LIB} android)
