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

    /** temperature／repetitionPenalty 傳負數＝跟模型 config.json。 */
    static native String nativeLoad(String configPath, int nThreads,
            float temperature, float repetitionPenalty, String mmapDir);
    static native void nativeSetHistoryRounds(int rounds);
    static native void nativeUnload();
    /** 清除多輪對話 history 同 KV。 */
    static native void nativeResetHistory();
    static native void nativeCancel();
    static native String nativeGenerate(String system, String user, int maxTokens,
            boolean enableThinking, boolean keepHistory, LocalLlmController.TokenSink sink);
    static native boolean nativeLastPromptOpenedThinking();
    static native String nativeLastError();
    static native String nativeLastStats();

    private MnnLlmNative() {}
}
