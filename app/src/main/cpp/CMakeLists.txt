cmake_minimum_required(VERSION 3.22.1)
project(microscope LANGUAGES C CXX)

if(NOT FFMPEG_DIR)
    message(FATAL_ERROR "FFMPEG_DIR must be set in local.properties")
endif()

include_directories(
    ${FFMPEG_DIR}/include
    ${FFMPEG_DEPS_DIR}/include
    ${FFMPEG_PREFIX_DIR}/include
)

add_library(microscope SHARED native_microscope.cpp)

set(FF_LIBS
    ${FFMPEG_DIR}/lib/libavformat.a
    ${FFMPEG_DIR}/lib/libavcodec.a
    ${FFMPEG_DIR}/lib/libavfilter.a
    ${FFMPEG_DIR}/lib/libswscale.a
    ${FFMPEG_DIR}/lib/libswresample.a
    ${FFMPEG_DIR}/lib/libavutil.a
)

file(GLOB DEP_LIBS_A "${FFMPEG_DEPS_DIR}/lib/*.a")
file(GLOB PREFIX_LIBS_A "${FFMPEG_PREFIX_DIR}/lib/*.a")

target_link_libraries(microscope
    -Wl,--start-group
    ${FF_LIBS}
    ${DEP_LIBS_A}
    ${PREFIX_LIBS_A}
    -Wl,--end-group
    android
    jnigraphics
    log
    z
    m
    dl
    mediandk
)
