package com.theeasiestway.opus;

/**
 * 取代 theeasiestway/android-opus-codec 的 opus.aar 裡面, 由 Kotlin 編譯出來的
 * com.theeasiestway.opus.Opus class - 純 Java 版, native method 簽名逐個對照
 * app/src/main/cpp/easyopus.cpp 的 JNI 函數名/簽名 (Java_com_theeasiestway_
 * opus_Opus_xxx), 一個字都沒有改, 保證 JNI binding 對得上。
 *
 * 這個 project 用 easyopus-jni-src 源碼自己
 * CMake 編譯出 libeasyopus.so (見 app/src/main/cpp/CMakeLists.txt), 這個
 * class 就是那個 native library 對應的 Java 入口。
 *
 * 這裡直接暴全部露兩組 public overload (byte[] 版與 short[] 版) 的
 * encode()/decode(), 因為根據這個 project 之前對 compiled opus.aar 做過
 * 的 javap/constant-pool 分析, easyopus.cpp 裡面 (short[], int) 這種
 * "raw int frameSize" 的 overload 在原本 aar 是 private (內部 helper),
 * public API 一定要用 (byte[]/short[], Constants.FrameSize) 這個簽名。
 *
 * encode() 的 native 簽名本身沒有 fec 參數, 所以 public encode(...,
 * FrameSize) 就是最終形態。decode() 的 native 簽名就有 fec, 但
 * XiaozhiAudioController.java 實際只是正在用沒有傳 fec 的兩參數
 * decode(shorts, FRAME_SIZE) 呼叫方式 - 所以下面
 * decode() 補多了一個 fec 預設 0 的兩參數 public overload, 對應回原本
 * aar 一定有的這個簽名。
 */
public class Opus {

    static {
        System.loadLibrary("easyopus");
    }

    public Opus() {}

    // ================= 編碼 =================

    public int encoderInit(Constants.SampleRate sampleRate, Constants.Channels channels, Constants.Application application) {
        return encoderInit(sampleRate.v, channels.v, application.v);
    }
    private native int encoderInit(int sampleRate, int numChannels, int application);

    public int encoderSetBitrate(Constants.Bitrate bitrate) {
        return encoderSetBitrate(bitrate.v);
    }
    private native int encoderSetBitrate(int bitrate);

    public int encoderSetComplexity(Constants.Complexity complexity) {
        return encoderSetComplexity(complexity.v);
    }
    private native int encoderSetComplexity(int complexity);

    public byte[] encode(byte[] bytes, Constants.FrameSize frameSize) {
        return encode(bytes, frameSize.v);
    }
    private native byte[] encode(byte[] bytes, int frameSize);

    public short[] encode(short[] shorts, Constants.FrameSize frameSize) {
        return encode(shorts, frameSize.v);
    }
    private native short[] encode(short[] shorts, int frameSize);

    public native void encoderRelease();

    // ================= 解碼 =================

    public int decoderInit(Constants.SampleRate sampleRate, Constants.Channels channels) {
        return decoderInit(sampleRate.v, channels.v);
    }
    private native int decoderInit(int sampleRate, int numChannels);

    public byte[] decode(byte[] bytes, Constants.FrameSize frameSize, int fec) {
        return decode(bytes, frameSize.v, fec);
    }
    /** fec 預設 0 (不用 forward error correction) 的 public overload -
     *  XiaozhiAudioController.java 一路都是用這個兩參數版。 */
    public byte[] decode(byte[] bytes, Constants.FrameSize frameSize) {
        return decode(bytes, frameSize.v, 0);
    }
    private native byte[] decode(byte[] bytes, int frameSize, int fec);

    public short[] decode(short[] shorts, Constants.FrameSize frameSize, int fec) {
        return decode(shorts, frameSize.v, fec);
    }
    /** 同上, short[] 版的兩參數 overload。 */
    public short[] decode(short[] shorts, Constants.FrameSize frameSize) {
        return decode(shorts, frameSize.v, 0);
    }
    private native short[] decode(short[] shorts, int frameSize, int fec);

    public native void decoderRelease();

    // ================= 工具 =================

    public native short[] convert(byte[] bytes);
    public native byte[] convert(short[] shorts);
}
