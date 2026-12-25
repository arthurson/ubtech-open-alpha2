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

# --- alpha2llama: pure-CPU llama.cpp + JNI bridge (GGUF local chat) ----------
# 2026-12: 本地離線對話（SmolLM2-360M-Instruct-Q4_K_M GGUF 等）用。源代碼
# vendor 自 llama.cpp b4667（MIT，見 llama/LICENSE），只編 CPU backend，唔
# 編 examples/server/tests；Android 舊 bionic 冇 posix_fadvise／madvise 同
# std::filesystem，vendored 兩個 file 已做最小 ifdef（見 llama/src/llama-mmap.cpp
# 與 llama/ggml/src/ggml-backend-reg.cpp）。CMake 3.10 相容寫法（唔用
# add_compile_definitions／target_link_options）。
set(ALPHA2LLAMA_DIR ${CMAKE_CURRENT_SOURCE_DIR}/llama)
set(ALPHA2LLAMA_SOURCES
        alpha2llama.cpp
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml.c
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml-alloc.c
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml-backend.cpp
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml-opt.cpp
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml-threading.cpp
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml-quants.c
        ${ALPHA2LLAMA_DIR}/ggml/src/gguf.cpp
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml-backend-reg.cpp
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml-cpu/ggml-cpu.c
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml-cpu/ggml-cpu.cpp
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml-cpu/ggml-cpu-aarch64.cpp
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml-cpu/ggml-cpu-hbm.cpp
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml-cpu/ggml-cpu-quants.c
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml-cpu/ggml-cpu-traits.cpp
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml-cpu/amx/amx.cpp
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml-cpu/amx/mmq.cpp
        ${ALPHA2LLAMA_DIR}/src/llama.cpp
        ${ALPHA2LLAMA_DIR}/src/llama-adapter.cpp
        ${ALPHA2LLAMA_DIR}/src/llama-arch.cpp
        ${ALPHA2LLAMA_DIR}/src/llama-batch.cpp
        ${ALPHA2LLAMA_DIR}/src/llama-chat.cpp
        ${ALPHA2LLAMA_DIR}/src/llama-context.cpp
        ${ALPHA2LLAMA_DIR}/src/llama-grammar.cpp
        ${ALPHA2LLAMA_DIR}/src/llama-hparams.cpp
        ${ALPHA2LLAMA_DIR}/src/llama-impl.cpp
        ${ALPHA2LLAMA_DIR}/src/llama-kv-cache.cpp
        ${ALPHA2LLAMA_DIR}/src/llama-mmap.cpp
        ${ALPHA2LLAMA_DIR}/src/llama-model-loader.cpp
        ${ALPHA2LLAMA_DIR}/src/llama-model.cpp
        ${ALPHA2LLAMA_DIR}/src/llama-quant.cpp
        ${ALPHA2LLAMA_DIR}/src/llama-sampling.cpp
        ${ALPHA2LLAMA_DIR}/src/llama-vocab.cpp
        ${ALPHA2LLAMA_DIR}/src/unicode.cpp
        ${ALPHA2LLAMA_DIR}/src/unicode-data.cpp)

add_library(alpha2llama SHARED ${ALPHA2LLAMA_SOURCES})
set_target_properties(alpha2llama PROPERTIES
        C_STANDARD 11
        CXX_STANDARD 17
        CXX_STANDARD_REQUIRED ON)
target_compile_definitions(alpha2llama PRIVATE GGML_USE_CPU _GNU_SOURCE)
target_include_directories(alpha2llama PRIVATE
        ${ALPHA2LLAMA_DIR}/include
        ${ALPHA2LLAMA_DIR}/src
        ${ALPHA2LLAMA_DIR}/ggml/include
        ${ALPHA2LLAMA_DIR}/ggml/src
        ${ALPHA2LLAMA_DIR}/ggml/src/ggml-cpu)
target_compile_options(alpha2llama PRIVATE
        -O3
        # armeabi-v7a NDK 預設 -mfpu=vfpv3-d16 冇 NEON，ggml-cpu 會跌落純純量好慢；
        # Alpha2 嘅 RK3288 Cortex-A17 支援 NEON/VFPv4，開咗快好多（本 target 只編呢部機）。
        -mfpu=neon-vfpv4
        -Wno-unused-function
        -Wno-unused-parameter
        -Wno-unused-variable
        -Wno-sign-compare)
target_link_libraries(alpha2llama m dl ${log-lib})
