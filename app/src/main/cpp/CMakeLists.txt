cmake_minimum_required(VERSION 3.22.1)
project(oktodrive_speex C)
include(FetchContent)
FetchContent_Declare(speexdsp
    GIT_REPOSITORY https://github.com/xiph/speexdsp.git
    GIT_TAG 1b28a0f61bc31162979e1f26f3981fc3637095c8)
FetchContent_GetProperties(speexdsp)
if(NOT speexdsp_POPULATED)
    FetchContent_Populate(speexdsp)
endif()
set(dsp "${speexdsp_SOURCE_DIR}/libspeexdsp")
add_library(oktodrive_speex SHARED speex_tx.c
    "${dsp}/preprocess.c" "${dsp}/filterbank.c" "${dsp}/fftwrap.c"
    "${dsp}/smallft.c" "${dsp}/mdf.c")
target_compile_definitions(oktodrive_speex PRIVATE FLOATING_POINT USE_SMALLFT EXPORT=)
target_include_directories(oktodrive_speex PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/speex" "${speexdsp_SOURCE_DIR}/include")
target_link_libraries(oktodrive_speex PRIVATE m)
