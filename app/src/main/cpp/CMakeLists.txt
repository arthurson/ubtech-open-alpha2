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
