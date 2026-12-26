cmake_minimum_required(VERSION 3.22.1)
project("rulebook_llama")

# llama.cpp 源码默认位于 android/third_party/llama.cpp（CI 或同步脚本拉取 b4659）
set(LLAMA_CPP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/llama.cpp" CACHE PATH "Path to llama.cpp source")
get_filename_component(LLAMA_CPP_DIR "${LLAMA_CPP_DIR}" ABSOLUTE)
if(DEFINED ENV{LLAMA_CPP_DIR} AND EXISTS "$ENV{LLAMA_CPP_DIR}/CMakeLists.txt")
    set(LLAMA_CPP_DIR "$ENV{LLAMA_CPP_DIR}")
endif()
if(NOT EXISTS "${LLAMA_CPP_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "未找到 llama.cpp 源码，请将 llama.cpp (b4659) 放到 android/third_party/llama.cpp")
endif()
message(STATUS "Using llama.cpp at: ${LLAMA_CPP_DIR}")

set(LLAMA_BUILD_COMMON ON CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)

add_subdirectory("${LLAMA_CPP_DIR}" build-llama)

add_library(rulebook_llama SHARED llama_bridge.cpp)
target_compile_features(rulebook_llama PRIVATE cxx_std_17)
target_include_directories(rulebook_llama PRIVATE
    "${LLAMA_CPP_DIR}/include"
    "${LLAMA_CPP_DIR}/common"
    "${LLAMA_CPP_DIR}/ggml/include")
target_link_libraries(rulebook_llama PRIVATE llama common android log)
