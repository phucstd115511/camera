cmake_minimum_required(VERSION 3.22)
project(ZoomForgeNative LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# OpenCV is required for the alignment/merge pipeline. The Android SDK package
# supplies core, imgproc and video together through its OpenCVConfig.cmake.
if(DEFINED ENV{OpenCV_DIR} AND NOT DEFINED OpenCV_DIR)
    set(OpenCV_DIR "$ENV{OpenCV_DIR}" CACHE PATH "OpenCV SDK CMake directory")
endif()
if(NOT DEFINED OpenCV_DIR)
    message(FATAL_ERROR
        "OpenCV_DIR is not set. Extract the OpenCV SDK and add "
        "opencv.dir=<sdk>/native/jni to local.properties "
        "(the align/merge stage needs OpenCV core, imgproc and video).")
endif()
find_package(OpenCV REQUIRED)
message(STATUS "OpenCV found: ${OpenCV_VERSION}")

if(ANDROID)
    find_library(log-lib log)
    find_library(android-lib android)
    find_library(jnigraphics-lib jnigraphics)

    add_library(
        zoomforge_native
        SHARED
        native_bridge.cpp
        burst_pipeline.cpp
        align_merge.cpp
        ai_super_res.cpp
    )
    target_include_directories(
        zoomforge_native PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${OpenCV_INCLUDE_DIRS}
    )

    # Android 15+ devices and Play require 16 KB-clean native libraries for
    # apps targeting API 35+. Keep the shared object aligned for 4/16 KB pages.
    target_link_options(zoomforge_native PRIVATE "-Wl,-z,max-page-size=16384")
    target_link_libraries(
        zoomforge_native
        ${OpenCV_LIBS}
        ${log-lib}
        ${android-lib}
        ${jnigraphics-lib}
    )

    # NCNN is optional. Its package config also wires static Vulkan dependencies.
    # Without it, ai_super_res.cpp compiles a graceful unavailable-backend stub.
    if(DEFINED NCNN_DIR AND EXISTS "${NCNN_DIR}/${ANDROID_ABI}/include/ncnn/net.h")
        find_package(ncnn REQUIRED
            PATHS "${NCNN_DIR}/${ANDROID_ABI}/lib/cmake/ncnn"
            NO_DEFAULT_PATH)
        target_link_libraries(zoomforge_native ncnn)
        target_compile_definitions(zoomforge_native PRIVATE ZOOMFORGE_HAVE_NCNN=1)
        message(STATUS "NCNN enabled: ${NCNN_DIR}/${ANDROID_ABI}")
    else()
        message(STATUS "NCNN not found — compiling SR stub; AI enhancement is disabled in this binary")
    endif()

    # Prevent model-specific configurations from allocating oversized tiles.
    target_compile_definitions(zoomforge_native PRIVATE ZOOMFORGE_MAX_TILE_SIZE=512)
else()
    # Host tests compile only the pure OpenCV algorithms; JNI/Android sources
    # belong to the Android shared library and are intentionally excluded.
    enable_testing()
    add_executable(align_merge_test align_merge_test.cpp align_merge.cpp)
    target_include_directories(
        align_merge_test PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${OpenCV_INCLUDE_DIRS}
    )
    target_link_libraries(align_merge_test ${OpenCV_LIBS})
    add_test(NAME align_merge_test COMMAND align_merge_test)

    add_executable(super_res_model_contract_test super_res_model_contract_test.cpp)
    target_include_directories(
        super_res_model_contract_test PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
    )
    add_test(NAME super_res_model_contract_test COMMAND super_res_model_contract_test)
endif()
