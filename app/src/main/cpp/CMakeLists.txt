cmake_minimum_required(VERSION 3.22)
project(ZoomForgeNative LANGUAGES CXX)

option(ZOOMFORGE_ALLOW_SR_STUB
    "Allow building without NCNN; super-resolution will be disabled"
    OFF)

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

    # Resolve NCNN from its SDK root and this Android ABI. Bypass the Android
    # toolchain's package-root re-rooting so ncnn_DIR is honored as an exact path.
    set(_ncnn_root "")
    if(DEFINED NCNN_DIR AND NOT "${NCNN_DIR}" STREQUAL "")
        if(IS_ABSOLUTE "${NCNN_DIR}")
            get_filename_component(_ncnn_root "${NCNN_DIR}" ABSOLUTE)
        else()
            get_filename_component(_repo_root "${CMAKE_CURRENT_LIST_DIR}/../../../.." ABSOLUTE)
            get_filename_component(_ncnn_root "${NCNN_DIR}" ABSOLUTE BASE_DIR "${_repo_root}")
        endif()
        set(NCNN_DIR "${_ncnn_root}")
    endif()

    if(_ncnn_root STREQUAL "")
        set(_ncnn_abi_dir "<NCNN_DIR unset>/${ANDROID_ABI}")
        set(_ncnn_package_dir "<NCNN_DIR unset>/${ANDROID_ABI}/lib/cmake/ncnn")
        set(_ncnn_header "<NCNN_DIR unset>/${ANDROID_ABI}/include/ncnn/net.h")
    else()
        set(_ncnn_abi_dir "${NCNN_DIR}/${ANDROID_ABI}")
        set(_ncnn_package_dir "${NCNN_DIR}/${ANDROID_ABI}/lib/cmake/ncnn")
        set(_ncnn_header "${NCNN_DIR}/${ANDROID_ABI}/include/ncnn/net.h")
    endif()

    if(_ncnn_root)
        set(ncnn_DIR "${NCNN_DIR}/${ANDROID_ABI}/lib/cmake/ncnn" CACHE PATH "" FORCE)
    else()
        set(ncnn_DIR "" CACHE PATH "" FORCE)
    endif()
    file(GLOB _ncnn_package_configs LIST_DIRECTORIES FALSE
        "${ncnn_DIR}/ncnnConfig.cmake"
        "${ncnn_DIR}/ncnn-config.cmake")

    if(_ncnn_root AND EXISTS "${_ncnn_header}" AND _ncnn_package_configs)
        find_package(ncnn REQUIRED NO_DEFAULT_PATH NO_CMAKE_FIND_ROOT_PATH)
        # The NCNN package exports <ABI>/include/ncnn as its include dir and
        # -fno-exceptions as an interface option. Our sources include
        # <ncnn/...> and use try/catch (OpenCV pipelines), so point the
        # include at the parent dir and drop -fno-exceptions propagation.
        set_target_properties(ncnn PROPERTIES
            INTERFACE_INCLUDE_DIRECTORIES "${_ncnn_abi_dir}/include"
            INTERFACE_COMPILE_OPTIONS "-fno-rtti")
        target_link_libraries(zoomforge_native ncnn)
        # Bundled glslang objects reference std::__ndk1::__hash_memory, which
        # NDK r27 libc++ no longer provides. Supply a local definition.
        target_sources(zoomforge_native PRIVATE hash_memory_shim.cpp)
        if(DEFINED NCNN_VERSION AND NOT "${NCNN_VERSION}" STREQUAL "")
            set(_ncnn_version "${NCNN_VERSION}")
        elseif(DEFINED ncnn_VERSION AND NOT "${ncnn_VERSION}" STREQUAL "")
            set(_ncnn_version "${ncnn_VERSION}")
        else()
            set(_ncnn_version "unknown")
        endif()
        target_compile_definitions(zoomforge_native PRIVATE
            ZOOMFORGE_HAVE_NCNN=1
            "ZOOMFORGE_NCNN_VERSION=\"${_ncnn_version}\"")
        message(STATUS "NCNN enabled: ${_ncnn_abi_dir}")
        message(STATUS "NCNN package version: ${_ncnn_version}")
    elseif(ZOOMFORGE_ALLOW_SR_STUB)
        message(WARNING
            "NCNN package not found; compiling the SR stub. Checked header='${_ncnn_header}' and package='${_ncnn_package_dir}'.")
    else()
        message(FATAL_ERROR
            "NCNN package not found. Checked root='${_ncnn_root}', ABI='${ANDROID_ABI}', header='${_ncnn_header}', and package='${_ncnn_package_dir}'. Set ncnn.dir to the NCNN SDK root or enable -DZOOMFORGE_ALLOW_SR_STUB=ON.")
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

    # burst_pipeline_test hardcodes /tmp/phase2_host_test for its log/export
    # paths (it freopens stderr there), so make sure the directory exists
    # before ctest runs it.
    file(MAKE_DIRECTORY "/tmp/phase2_host_test")
    add_executable(burst_pipeline_test
        burst_pipeline_test.cpp
        burst_pipeline.cpp
        align_merge.cpp
        ai_super_res.cpp
    )
    target_include_directories(
        burst_pipeline_test PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${OpenCV_INCLUDE_DIRS}
    )
    # Link only the modules the host test actually uses. ${OpenCV_LIBS} also
    # pulls viz/videoio/hdf/imgcodecs, whose optional deps (VTK, HDF5,
    # libjxl, OpenEXR) are exactly what the test's imwrite stub avoids;
    # linking them would break the host build on machines without them.
    target_link_libraries(burst_pipeline_test
        opencv_core
        opencv_imgproc
        opencv_photo
        opencv_video
    )
    add_test(NAME burst_pipeline_test COMMAND burst_pipeline_test)
endif()
