# libjxl's decoder, built from the source the fetchLibjxl task checks out, and the JNI layer over
# it. Only what decoding needs is built: libjxl's encoder, tools, tests, image formats and JPEG
# transcoding are switched off, and its targets are left out of "all", so only those this links
# are compiled.
cmake_minimum_required(VERSION 3.22.1)
project(cameraview_jxl C CXX)

if(NOT LIBJXL_SOURCE_DIR OR NOT EXISTS "${LIBJXL_SOURCE_DIR}/CMakeLists.txt")
  message(FATAL_ERROR "LIBJXL_SOURCE_DIR must name a libjxl checkout; fetchLibjxl makes one")
endif()

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# The debug variant is what the device tests run, on real pictures. At the NDK's debug -O0,
# libjxl decodes tens of times slower: a 2048x1365 preview in 24 tiles took over 20 seconds on an
# emulator and timed a test out. So the debug build is optimised too, keeping its debug info; the
# later -O2 is the one the compiler follows.
string(APPEND CMAKE_C_FLAGS_DEBUG " -O2")
string(APPEND CMAKE_CXX_FLAGS_DEBUG " -O2")

function(cameraview_jxl_option name value)
  set(${name} ${value} CACHE BOOL "" FORCE)
endfunction()

cameraview_jxl_option(BUILD_SHARED_LIBS OFF)
cameraview_jxl_option(BUILD_TESTING OFF)
cameraview_jxl_option(JPEGXL_ENABLE_TOOLS OFF)
cameraview_jxl_option(JPEGXL_ENABLE_DEVTOOLS OFF)
cameraview_jxl_option(JPEGXL_ENABLE_DOXYGEN OFF)
cameraview_jxl_option(JPEGXL_ENABLE_MANPAGES OFF)
cameraview_jxl_option(JPEGXL_ENABLE_BENCHMARK OFF)
cameraview_jxl_option(JPEGXL_ENABLE_EXAMPLES OFF)
cameraview_jxl_option(JPEGXL_ENABLE_JNI OFF)
cameraview_jxl_option(JPEGXL_ENABLE_SJPEG OFF)
cameraview_jxl_option(JPEGXL_ENABLE_OPENEXR OFF)
cameraview_jxl_option(JPEGXL_ENABLE_VIEWERS OFF)
cameraview_jxl_option(JPEGXL_ENABLE_PLUGINS OFF)
cameraview_jxl_option(JPEGXL_ENABLE_TCMALLOC OFF)
cameraview_jxl_option(JPEGXL_ENABLE_FUZZERS OFF)
cameraview_jxl_option(JPEGXL_ENABLE_TRANSCODE_JPEG OFF)
cameraview_jxl_option(JPEGXL_BUNDLE_LIBPNG OFF)
# skcms converts between colour profiles; lcms2, its alternative, is not fetched.
cameraview_jxl_option(JPEGXL_ENABLE_SKCMS ON)
cameraview_jxl_option(JPEGXL_ENABLE_BOXES ON)
cameraview_jxl_option(JPEGXL_FORCE_SYSTEM_BROTLI OFF)
cameraview_jxl_option(JPEGXL_FORCE_SYSTEM_HWY OFF)
cameraview_jxl_option(HWY_ENABLE_TESTS OFF)
cameraview_jxl_option(HWY_ENABLE_EXAMPLES OFF)
cameraview_jxl_option(HWY_ENABLE_CONTRIB OFF)
cameraview_jxl_option(HWY_ENABLE_INSTALL OFF)
cameraview_jxl_option(BROTLI_DISABLE_TESTS ON)

add_subdirectory("${LIBJXL_SOURCE_DIR}" libjxl EXCLUDE_FROM_ALL)

add_library(cameraview_jxl SHARED jxl_jni.cc)
target_compile_options(cameraview_jxl PRIVATE -Wall -Werror -fvisibility=hidden)
target_link_libraries(cameraview_jxl PRIVATE
  jxl_dec
  jxl_cms
  jxl_threads
  brotlidec
  jnigraphics
  log)
# Only the JNI methods are exported, and the libraries' unused code goes.
target_link_options(cameraview_jxl PRIVATE
  -Wl,--gc-sections
  -Wl,--exclude-libs,ALL)
