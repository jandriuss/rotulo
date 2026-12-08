# Motores nativos de Rótulo: voz (whisper.cpp) y modelo de lenguaje para mejorar la traducción (llama.cpp).
# Ambos comparten el mismo ggml (el de llama.cpp). El código se descarga en CI (.github/workflows/build-apk.yml):
#   git clone --depth 1 --branch v1.9.6 https://github.com/ggml-org/whisper.cpp app/src/main/cpp/whisper.cpp
#   git clone --depth 1 --branch b13057 https://github.com/ggml-org/llama.cpp   app/src/main/cpp/llama.cpp
cmake_minimum_required(VERSION 3.22.1)

# Siempre optimizado, aunque el APK sea de depuración: sin -O3 la IA sería decenas de veces más lenta
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
project(rotulo_native C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(WHISPER_DIR ${CMAKE_SOURCE_DIR}/whisper.cpp)
set(LLAMA_DIR ${CMAKE_SOURCE_DIR}/llama.cpp)
foreach(d ${WHISPER_DIR}/src/whisper.cpp ${LLAMA_DIR}/include/llama.h)
    if(NOT EXISTS ${d})
        message(FATAL_ERROR "Falta ${d}")
    endif()
endforeach()
file(READ "${WHISPER_DIR}/CMakeLists.txt" MAIN_CMAKE_CONTENT)
string(REGEX MATCH "project\\(\"whisper\\.cpp\" VERSION ([0-9]+\\.[0-9]+\\.[0-9]+)\\)" VERSION_MATCH "${MAIN_CMAKE_CONTENT}")
set(WHISPER_VERSION "${CMAKE_MATCH_1}")

# ggml + llama (estáticos). En 64 bits: instrucciones ARMv8.2 (dotprod + fp16); Kotlin revisa /proc/cpuinfo antes de cargar.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
if(${ANDROID_ABI} STREQUAL "arm64-v8a")
    set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
endif()
foreach(o LLAMA_BUILD_COMMON LLAMA_BUILD_TOOLS LLAMA_BUILD_EXAMPLES LLAMA_BUILD_TESTS LLAMA_BUILD_SERVER LLAMA_CURL LLAMA_BUILD_APP LLAMA_BUILD_UI LLAMA_OPENSSL)
    set(${o} OFF CACHE BOOL "" FORCE)
endforeach()
add_subdirectory(${LLAMA_DIR} llama)

set(NATIVE_SOURCES ${WHISPER_DIR}/src/whisper.cpp ${CMAKE_SOURCE_DIR}/rotulo_whisper.c ${CMAKE_SOURCE_DIR}/rotulo_llm.c)
if(EXISTS ${WHISPER_DIR}/src/aneforge/whisper-aneforge.cpp)
    list(APPEND NATIVE_SOURCES ${WHISPER_DIR}/src/aneforge/whisper-aneforge.cpp)
endif()
add_library(rotulo_whisper SHARED ${NATIVE_SOURCES})
target_compile_definitions(rotulo_whisper PRIVATE GGML_USE_CPU WHISPER_VERSION="${WHISPER_VERSION}")
if(${ANDROID_ABI} STREQUAL "arm64-v8a")
    target_compile_options(rotulo_whisper PRIVATE -march=armv8.2-a+dotprod+fp16)
endif()
target_compile_options(rotulo_whisper PRIVATE -O3 -ffunction-sections -fdata-sections -Wno-deprecated-declarations)
target_link_options(rotulo_whisper PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
target_include_directories(rotulo_whisper PRIVATE ${WHISPER_DIR}/include ${WHISPER_DIR}/src)
find_library(LOG_LIB log)
target_link_libraries(rotulo_whisper llama ggml ${LOG_LIB} android)
