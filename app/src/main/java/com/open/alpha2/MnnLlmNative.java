package com.open.alpha2;

import android.os.Build;
import android.util.Log;

/** MNN-LLM JNI（libalpha2mnn）。MNN-LLM 要 API 21+。 */
final class MnnLlmNative {
    static final boolean AVAILABLE = load();

    private static boolean load() {
        if (Build.VERSION.SDK_INT < 21) return false;
        try {
            // Android 6 之前的 linker 唔會喺 app lib 目錄解依賴，要按次序逐個載。
            for (String lib : new String[] {"c++_shared", "MNN", "MNN_Express",
                    "llm", "alpha2mnn"}) {
                System.loadLibrary(lib);
            }
            return true;
        } catch (Throwable t) {
            Log.w("MnnLlmNative", "MNN native libraries unavailable", t);
            return false;
        }
    }

    static native String nativeLoad(String configPath, int nThreads, String mmapDir);
    /** card 嘅取樣設定，下次生成生效；負數＝跟模型 config.json。 */
    static native void nativeSetSampling(float temperature, float topP, int topK,
            float minP, float repetitionPenalty);
    static native void nativeSetHistoryRounds(int rounds);
    static native void nativeUnload();
    /** 清除多輪對話 history 同 KV。 */
    static native void nativeResetHistory();
    static native void nativeCancel();
    static native String nativeGenerate(String system, String user, int maxTokens,
            boolean enableThinking, boolean keepHistory,
            float temperature, float topP, int topK, float repetitionPenalty,
            LocalLlmController.TokenSink sink);
    static native boolean nativeLastPromptOpenedThinking();
    static native String nativeLastError();
    static native String nativeLastStats();

    private MnnLlmNative() {}
}
