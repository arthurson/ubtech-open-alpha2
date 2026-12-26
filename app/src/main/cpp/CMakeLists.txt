# easyopus JNI 橋接層 - 原本來自 theeasiestway/android-opus-codec 的
# easyopus-jni-src, 用來將 Java 側 com.theeasiestway.opus.Opus 的 native
# method call 轉駁去 libopus 的 C API (opus_encoder_*/opus_decoder_* 等)。
#
# 2026-08: 這個 CMake build 取代了之前直接用 app/libs/opus.aar (內含預編譯
# 的 libeasyopus.so + libopus.so + libopusenc.so) 的做法, 改為在專案裡面
# 自己編譯 libeasyopus.so, 只是 link 一個由 Arthur 提供的新版
# prebuilt/armeabi-v7a/libopus.so (opus 1.5.x 系, 帶 DRED, 已驗證有齊
# opus_encoder_create/opus_encode/opus_decoder_create/opus_decode 等
# CodecOpus.cpp 用到的全部 symbol - 見 nm -D 輸出記錄)。
#
# 沒有再 link opusenc: 原本上游 template 有 add_library(opusenc ...), 但
# CodecOpus.cpp 全程只用 <opus.h> 的 raw OpusEncoder/OpusDecoder API,
# 完全沒有用到 libopusenc (Ogg-Opus 封裝格式) 的任何 ope_* 函數 - 這個
# project 只是做 raw frame streaming (小智 WebSocket 協議), 不涉及
# Ogg 容器, 所以刪走這個冗餘 dependency。

cmake_minimum_required(VERSION 3.10.2)

project("easyopus")

# 2026-09-09 guard：prebuilt/libopus.so 得 armeabi-v7a 一份，鬆 abiFilters
# 會變成難明的缺檔錯，早些死得明白。
if(NOT ANDROID_ABI STREQUAL "armeabi-v7a")
  message(FATAL_ERROR "easyopus 只支援 armeabi-v7a（prebuilt 淨係得呢個 ABI），got: ${ANDROID_ABI}")
endif()

add_library( # 編譯出來的 .so 名 -> libeasyopus.so, Java 側
             # System.loadLibrary("easyopus") 會找這個名
             easyopus

             SHARED

             codec/CodecOpus.cpp
             utils/SamplesConverter.cpp
             easyopus.cpp)

# CodecOpus.h 寫 #include <opus.h> (沒有 opus/ prefix), 所以 include path
# 要指去 include/opus 這一層, 不是 include 本身。opus.h/opus_defines.h/
# opus_types.h 三個標準 header 來自官方 libopus-dev 1.4-1build1 package
# (Ubuntu archive), C API 簽名長年不變, 與 Arthur 提供的新版
# libopus.so (1.5.x 系) ABI 相容。
include_directories(${CMAKE_CURRENT_SOURCE_DIR}/include/opus)

# --- prebuilt libopus.so (Arthur 提供, armeabi-v7a only) ---
add_library(opus SHARED IMPORTED)
set_target_properties(opus PROPERTIES
        IMPORTED_LOCATION ${CMAKE_CURRENT_SOURCE_DIR}/prebuilt/${ANDROID_ABI}/libopus.so)

find_library(log-lib log)

target_link_libraries( easyopus
                        opus
                        ${log-lib} )

# --- alpha2mnn: MNN-LLM JNI bridge (MNN 3.6.2 source in mnn/, see mnn/README.md) ---
# 2026-12: MNN 由 prebuilt .so 改為用 vendored source code 自己編譯
# (add_subdirectory(mnn))。只編 JNI 需要嘅部分：armeabi-v7a、CPU only、
# MNN core + Express + llm；其餘 demo/tool/test/converter/GPU backend 全部關。
set(MNN_DIR ${CMAKE_CURRENT_SOURCE_DIR}/mnn)
set(MNN_BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(MNN_SEP_BUILD ON CACHE BOOL "" FORCE)
set(MNN_BUILD_LLM ON CACHE BOOL "" FORCE)
set(MNN_BUILD_LLM_OMNI OFF CACHE BOOL "" FORCE)
set(MNN_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(MNN_BUILD_DEMO OFF CACHE BOOL "" FORCE)
set(MNN_BUILD_TEST OFF CACHE BOOL "" FORCE)
set(MNN_BUILD_BENCHMARK OFF CACHE BOOL "" FORCE)
set(MNN_BUILD_CONVERTER OFF CACHE BOOL "" FORCE)
set(MNN_BUILD_OPENCV OFF CACHE BOOL "" FORCE)
set(MNN_BUILD_AUDIO OFF CACHE BOOL "" FORCE)
set(MNN_BUILD_DIFFUSION OFF CACHE BOOL "" FORCE)
set(MNN_BUILD_TRAIN OFF CACHE BOOL "" FORCE)
set(MNN_BUILD_QUANTOOLS OFF CACHE BOOL "" FORCE)
set(MNN_BUILD_CODEGEN OFF CACHE BOOL "" FORCE)
set(MNN_USE_SSE OFF CACHE BOOL "" FORCE)
set(MNN_ARM82 OFF CACHE BOOL "" FORCE)
set(MNN_OPENCL OFF CACHE BOOL "" FORCE)
set(MNN_VULKAN OFF CACHE BOOL "" FORCE)
set(MNN_OPENGL OFF CACHE BOOL "" FORCE)
set(MNN_METAL OFF CACHE BOOL "" FORCE)
set(MNN_COREML OFF CACHE BOOL "" FORCE)
set(MNN_NNAPI OFF CACHE BOOL "" FORCE)
set(MNN_LLM_BUILD_DEMO OFF CACHE BOOL "" FORCE)
set(MNN_LLM_BUILD_TEST OFF CACHE BOOL "" FORCE)
set(LLM_SUPPORT_HTTP_RESOURCE OFF CACHE BOOL "" FORCE)
set(MNN_USE_LOGCAT ON CACHE BOOL "" FORCE)
# MNN 嘅 Android CMake 會將 CMAKE_LIBRARY_OUTPUT_DIRECTORY 改做
# ${NATIVE_LIBRARY_OUTPUT}/${ANDROID_ABI}。AGP 本身已經指去 .../obj/armeabi-v7a，
# 所以俾佢上一層，令 MNN 嘅 .so 同 alpha2mnn/easyopus 落同一個目錄。
set(NATIVE_LIBRARY_OUTPUT "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}/.." CACHE PATH "" FORCE)
set(NATIVE_INCLUDE_OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/mnn-headers" CACHE PATH "" FORCE)
# libllm 嘅 public API 同 alpha2mnn 都用 C++17；設成 17 令 MNN 唔好強制降返 C++11。
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
add_subdirectory(${MNN_DIR} ${CMAKE_CURRENT_BINARY_DIR}/mnn)

# Debug APK 都係實際派嘅 APK；MNN 如果照 Debug 用 -O0 會令 LLM 推理慢到
# 唔能用，所以 MNN 自己嘅 target 喺 Debug config 都強制 -O3 / NDEBUG。
foreach(_mnn_tgt MNNCore MNNCV MNNMath MNNTransform MNNUtils MNNCPU MNNARM32
                  MNN_Express llm MNN)
  if(TARGET ${_mnn_tgt})
    target_compile_options(${_mnn_tgt} PRIVATE
            $<$<CONFIG:Debug>:-O3>
            $<$<CONFIG:Debug>:-DNDEBUG>)
  endif()
endforeach()

add_library(alpha2mnn SHARED alpha2mnn.cpp)
set_target_properties(alpha2mnn PROPERTIES CXX_STANDARD 17 CXX_STANDARD_REQUIRED ON)
target_include_directories(alpha2mnn PRIVATE
        ${MNN_DIR}/include
        ${MNN_DIR}/transformers/llm/engine/include)
target_link_libraries(alpha2mnn llm MNN MNN_Express ${log-lib})
