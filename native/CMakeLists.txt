# Whisper speech engine for the phone (arm64-v8a), built from whisper.cpp's official v1.9.2 source,
# downloaded and checked by SHA-256 at build time (nothing large is kept in Git).
cmake_minimum_required(VERSION 3.22)
project(vbwhisper LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
include(FetchContent)
FetchContent_Declare(whisper
  URL https://github.com/ggml-org/whisper.cpp/archive/refs/tags/v1.9.2.tar.gz
  URL_HASH SHA256=a6abd064fcca8b85e794d205abf328c522e9451db43a3eadc178b883b7d0e9cd
  DOWNLOAD_EXTRACT_TIMESTAMP TRUE)
FetchContent_MakeAvailable(whisper)
add_library(vbwhisper SHARED speech.cpp)
target_link_libraries(vbwhisper PRIVATE whisper android log)
target_link_options(vbwhisper PRIVATE -Wl,-z,max-page-size=16384)
