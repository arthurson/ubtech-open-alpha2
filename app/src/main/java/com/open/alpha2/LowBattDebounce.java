package com.open.alpha2;

/**
 * 低電量「關機」確認（純 java.*，可單元測試）。
 *
 * <p>胸板 0x80 電量每 ~6s 一次，而且負載下電壓下陷會令讀數暫時偏低（DeviceStatus 註解亦承認讀數喺
 * 放電停載後會回彈）。以前單一次 ≤5% 讀數就即時觸發關機 handshake。省電／鎖舵機係安全方向，維持即時；
 * 關機係不可逆，要連續 {@link #CONFIRM_READINGS} 次（≈18s）都 ≤ 門檻先觸發。
 * 任何一次讀數高過門檻、或者充電，連續計數歸零。</p>
 */
final class LowBattDebounce {
    static final int CONFIRM_READINGS = 3;

    private int streak = 0;

    /** @return true＝已連續足夠次數低過門檻（呼叫方自行確保只觸發一次）。 */
    boolean onReading(int pct, boolean charging, int thresholdPct) {
        if (charging || pct < 0 || pct > thresholdPct) {
            streak = 0;
            return false;
        }
        if (streak < CONFIRM_READINGS) streak++;
        return streak >= CONFIRM_READINGS;
    }

    void reset() {
        streak = 0;
    }
}
