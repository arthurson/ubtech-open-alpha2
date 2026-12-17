package com.open.alpha2;

/**
 * Crash-restart 保護（純 java.*，可單元測試；儲存由 MainActivity 用 SharedPreferences 負責）。
 *
 * <p>MainActivity.installCrashRestartHandler 以前每次未捕捉例外都 1.5 秒後重啟；啟動階段即 crash
 * 就會變成每 1.5 秒一個重啟循環，機械人 CPU／serial 被洗，亦令人難以 adb 介入。
 * 規則：{@link #WINDOW_MS} 內累計 {@link #MAX_CRASHES} 次（含今次）即停止自動重啟。
 * 運行夠耐（舊紀錄跌出窗口）就自動回復正常。</p>
 */
final class CrashLoopGuard {
    static final int MAX_CRASHES = 3;
    static final long WINDOW_MS = 60_000L;

    private CrashLoopGuard() {
    }

    /** 把 now 加入 csv（逗號分隔的 epoch ms），丟棄窗口外同無效／未來（時鐘被撥）嘅紀錄。 */
    static String record(String csv, long now) {
        StringBuilder sb = new StringBuilder();
        if (csv != null) {
            for (String part : csv.split(",")) {
                long t;
                try {
                    t = Long.parseLong(part.trim());
                } catch (NumberFormatException e) {
                    continue;
                }
                if (t > now || now - t > WINDOW_MS) continue;
                if (sb.length() > 0) sb.append(',');
                sb.append(t);
            }
        }
        if (sb.length() > 0) sb.append(',');
        sb.append(now);
        return sb.toString();
    }

    /** csv（record() 之後）內紀錄少於 MAX_CRASHES 才容許自動重啟。 */
    static boolean restartAllowed(String csv) {
        if (csv == null || csv.isEmpty()) return true;
        return csv.split(",").length < MAX_CRASHES;
    }
}
