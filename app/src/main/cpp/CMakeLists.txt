cmake_minimum_required(VERSION 3.22)
project(ZoomForgeNative LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# --- Logging / minimal C++ runtime ----------------------------------------
find_library(log-lib log)
find_library(android-lib android)

# --- OpenCV (Android SDK prebuilt) ---------------------------------------
# Path convention: ANDROID_NDK/opencv/sdk/native/jni/CMakeLists.txt
# Expects: OpenCV_DIR set by the Gradle externalNativeBuild cmake.arg or env.
if(DEFINED ENV{OpenCV_DIR} AND NOT DEFINED OpenCV_DIR)
    set(OpenCV_DIR "$ENV{OpenCV_DIR}" CACHE PATH "OpenCV Android SDK jni dir")
endif()
if(DEFINED OpenCV_DIR)
    find_package(OpenCV REQUIRED)
    message(STATUS "OpenCV found: ${OpenCV_VERSION}")
else()
    message(FATAL_ERROR
        "OpenCV_DIR is not set. Extract the OpenCV Android SDK and add "
        "opencv.dir=<sdk>/native/jni to local.properties "
        "(the align/merge stage needs OpenCV core, imgproc and calib3d).")
endif()

# --- Native library -------------------------------------------------------
add_library(
    zoomforge_native
    SHARED
    native_bridge.cpp
    burst_pipeline.cpp
    align_merge.cpp
    ai_super_res.cpp
)

# --- 16 KB page size -------------------------------------------------------
# Android 15+ can run on 4/16 KB page kernels, and Play requires 16 KB-clean
# native libs for apps targeting API 35+. Without this link flag the .so is
# built with 4 KB alignment and the loader refuses it at runtime.
if(ANDROID)
    target_link_options(zoomforge_native PRIVATE "-Wl,-z,max-page-size=16384")
endif()

target_include_directories(
    zoomforge_native PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${OpenCV_INCLUDE_DIRS}
)

find_library(jnigraphics-lib jnigraphics)

# --- NCNN (optional) ------------------------------------------------------
# Point NCNN_DIR at the release root (the directory holding <abi>/include and
# <abi>/lib). The shipped ncnnConfig.cmake resolves glslang/SPIRV/Vulkan for
# the static Vulkan build; linking libncnn.a by hand misses those.
# When absent, ai_super_res.cpp compiles its stub engine and the app degrades
# gracefully (AI Enhance logs "model unavailable" and returns the merged image).
if(DEFINED NCNN_DIR AND EXISTS "${NCNN_DIR}/${ANDROID_ABI}/include/ncnn/net.h")
    find_package(ncnn REQUIRED
        PATHS "${NCNN_DIR}/${ANDROID_ABI}/lib/cmake/ncnn"
        NO_DEFAULT_PATH)
    set(ZOOMFORGE_HAVE_NCNN ON)
    message(STATUS "NCNN enabled: ${NCNN_DIR}/${ANDROID_ABI}")
else()
    message(STATUS "NCNN not found — super-resolution compiles as a stub")
endif()

# jvm is the desktop JVM import library: it does not exist for Android ABIs and
# the ART runtime provides the JNI symbols at load time.
target_link_libraries(
    zoomforge_native
    ${OpenCV_LIBS}
    ${log-lib}
    ${android-lib}
    ${jnigraphics-lib}
)

if(ZOOMFORGE_HAVE_NCNN)
    target_link_libraries(zoomforge_native ncnn)
    target_compile_definitions(zoomforge_native PRIVATE ZOOMFORGE_HAVE_NCNN=1)
endif()

# --- Tiling guard: cap per-tile memory so a 4K input never OOMs -----------
# (enforced at runtime in burst_pipeline.cpp; documented here for Phase 3)
add_compile_definitions(ZOOMFORGE_MAX_TILE_PX=4096)

# --- Host-side unit tests (pure C++ + OpenCV, no Android) -----------------
# Build with: cmake -B build_host .. -DOpenCV_DIR=<opencv>/native/jni
#            cmake --build build_host --target align_merge_test
# Run on host: ./build_host/align_merge_test
if(ANDROID OR ANDROID_NDK)
    # Skip the host test target on Android; it links host OpenCV.
else()
    enable_testing()
    add_executable(align_merge_test align_merge_test.cpp)
    target_include_directories(align_merge_test PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
    target_link_libraries(align_merge_test ${OpenCV_LIBS} pthread)
    add_test(NAME align_merge_test COMMAND align_merge_test)
endif()