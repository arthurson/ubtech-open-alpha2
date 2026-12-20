package com.open.alpha2;

import java.util.List;
import java.util.Locale;

/**
 * JVM 測試用 TtsCenter stub：唔碰 Android TextToSpeech，只記錄 singLines 呼叫同
 * 提供可調校嘅 readiness／busy／結果，等 SingingCenter 可以獨立測。
 */
public final class TtsCenter {
    public static final int SING_COMPLETED = 0;
    public static final int SING_STOPPED = 1;
    public static final int SING_ERROR = 2;
    public static final int SING_NOT_READY = 3;
    public static final int SING_BUSY = 4;

    public volatile boolean ready = true;
    public volatile boolean singing = false;
    public volatile int nextOutcome = SING_COMPLETED;
    public volatile int singCalls = 0;
    public volatile List<SingingPlan.Line> lastLines;
    public volatile Locale lastLocale;

    public boolean isReady() {
        return ready;
    }

    public boolean isSinging() {
        return singing;
    }

    public int singLines(List<SingingPlan.Line> lines, Locale locale) {
        singCalls++;
        lastLines = lines;
        lastLocale = locale;
        if (!ready) return SING_NOT_READY;
        if (singing) return SING_BUSY;
        return nextOutcome;
    }
}
