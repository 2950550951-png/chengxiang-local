cmake_minimum_required(VERSION 3.22.1)
project(chengxiang LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

file(GLOB NCNN_DIRS "${CMAKE_SOURCE_DIR}/ncnn-*-android-vulkan")
if(NOT NCNN_DIRS)
    message(FATAL_ERROR "ncnn prebuilt not found. Run scripts/fetch-ncnn.sh or CI.")
endif()
list(GET NCNN_DIRS 0 NCNN_ROOT)
set(ncnn_DIR "${NCNN_ROOT}/${ANDROID_ABI}/lib/cmake/ncnn")
find_package(ncnn REQUIRED)

add_library(chengxiang SHARED ncnn_engine.cpp)
target_include_directories(chengxiang PRIVATE ${CMAKE_SOURCE_DIR})
target_link_libraries(chengxiang ncnn c++_shared android jnigraphics)
