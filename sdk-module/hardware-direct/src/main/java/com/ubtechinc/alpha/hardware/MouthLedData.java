package com.ubtechinc.alpha.hardware;

/**
 * Thin value-object wrapper around {@link LedControl#ledSetMouth(int, int, int, int, int)}.
 *
 * UNVERIFIED PROVENANCE: unlike header_ledSetHead5Mic/header_ledSetEye5Mic (real AIDL
 * Alpha2RobotApi 上的方法，已對照 SDK 原始碼確認），此類別「不」包裝任何
 * AIDL／alpha2serverlib 方法——本專案另外使用的 AIDL
 * 介面中根本沒有「嘴部 LED」這種東西。它包裝的是 com.ubtechinc.mic5.LedControl，一個
 * 原生 JNI 類別（由 libhead_led.so 支撐），出自另一個示範 APK
 * (alpha2demo).
 *
 * 欄位語意——最終版，已由真實硬體上的手動測試確認（見
 * logcat_2026-07-03_01-03-06.txt 及其後涵蓋每個
 * 欄位的逐一手動掃描）。在定案之前，經歷了兩次較早的錯誤猜測——
 * Java 參數順序本身從未改變（已由 ARM 反組譯
 * libhead_led.so 對照原生方法宣告的簽章確認），改變的只是每個
 * 位置被認為代表什麼：
 *
 *   第 1 個參數（runTime）       ——在此硬體上試過的每個值都沒有確認的效果。
 *                               僅因為它是原生方法的第 1 個而保留
 *                               parameter; true purpose unknown.
 *   2nd arg (breatheSpeedMs) - breathing/fade speed. 500 -> ~500ms fade-in + ~500ms
 *                              淡出，即約 1 秒的呼吸週期。這就是
 *                              the simplified "breathing" preset's slider controls.
 *   3rd arg (offDurationMs) - off-duration between blinks/cycles. 1000 -> roughly a
 *                              1-second pause per cycle (one blink, one pause, repeat).
 *                              在 breathing() 預設中預設為 0（不暫停）。
 *   第 4 個參數（playDurationMs）——整個效果的總播放／運行時間。10000 會播放
 *                              for ~10 seconds. The breathing() preset always passes
 *                              此處不使用 Integer.MAX_VALUE，改為依賴呼叫端
 *                              明確啟動／停止效果（例如括住
 *                              TTS 開始／結束），而不是固定的計時長度——見
 *                              MainActivity's speech/tts handling.
 *   第 5 個參數（effectMode）——已確認至關重要：必須恰為 1，否則 LED 完全
 *                              不會發出任何可見的光，不論其他每個
 *                              欄位的值為何。試過 0、2 與 9，皆
 *                              沒有光。其他未試過的值是否有不同的作用
 *                              (e.g. matching header_ledSetEye5Mic's own "dual"=3) is
 *                              尚未確認——只知道 1 有效。
 *
 * 控制路徑說明：全部嘴燈經 {@link DirectLedController#setMouth} 排隊
 * （DRIVER_LOCK 全局驅動鎖），與頭/眼/pad/wifi 燈排同一條隊，一次一個
 * open→ioctl→close。絕對不可以直接 LedControl.open() 另起爐灶——舊驅動
 * 頂不順併發 open，disco 每秒 refresh 個嘴撞正頭/眼 10Hz 已經試過硬 hang
 * 整部機（無 ANR、adb 齊死，幾日後隨時發作）。
 */
public final class MouthLedData {
    /** 在此硬體上沒有確認的效果；真正用途不明。 */
    public final int runTime;

    /** 呼吸／淡入淡出速度（毫秒）。500 -> 約 500ms 淡入＋約 500ms 淡出（約 1
     * 秒的呼吸週期）。這就是呼吸預設的滑桿所控制的。 */
    public final int breatheSpeedMs;

    /** 閃爍／週期之間的關閉時間（毫秒）。1000 -> 每個週期大約停頓 1 秒。 */
    public final int offDurationMs;

    /** 整個效果的總播放／運行時間（毫秒）。10000 -> 約 10 秒；此處未設定／預
     * 設則播放最長可用時間。 */
    public final int playDurationMs;

    /** 必須恰為 1，否則 LED 完全不會發出任何可見的光。已確認至關重要——見類別
     * javadoc。 */
    public final int effectMode;

    public MouthLedData(int runTime, int breatheSpeedMs, int offDurationMs, int playDurationMs, int effectMode) {
        this.runTime = runTime;
        this.breatheSpeedMs = breatheSpeedMs;
        this.offDurationMs = offDurationMs;
        this.playDurationMs = playDurationMs;
        this.effectMode = effectMode;
    }

    /**
     * 呼吸 LED 預設。breatheSpeedMs 是簡化版 UI 中唯一公開的旋鈕（滑桿範圍
     * 100-1000，預設 150）；playDurationMs 一律是 Integer.MAX_VALUE（最長可
     * 用的播放時間），因為呼叫端現在是手動啟動／停止它（例如圍繞 TTS 開始／
     * 結束），而不是依賴固定的計時長度。offDurationMs 依已確認的測試預設為 0。
     */
    public static MouthLedData breathing(int breatheSpeedMs) {
        return new MouthLedData(Integer.MAX_VALUE, breatheSpeedMs, 0, Integer.MAX_VALUE, 1);
    }

    /**
     * 透過 {@link DirectLedController#setMouth} 發出嘴部效果，也就是與每個頭
     * 部／眼睛／pad／wifi LED 呼叫相同的 DRIVER_LOCK 之下（open →
     * ledSetMouth(...) → close，一次一個）。此處絕不直接 open() 驅動程式——並
     * 行 open() 會讓 /dev/led_eye 嚴重卡死（沒有 ANR，adb 也斷線）。
     *
     * 回傳值備註（不變，現在經由 DirectLedController）：ledSetMouth 的原始結
     * 果相對於一般的 JNI boolean 慣例是「反過來」的，已透過反組譯
     * libhead_led.so（arm-linux-gnueabihf-objdump，並對照共用相同模式的
     * ledSetEye/ledSetHead 檢查）確認：它內部呼叫 ioctl(fd, cmd, &struct)，
     * 在 ioctl 成功時回傳 0（JNI false），只有在 ioctl 失敗時才回傳非零值
     * （0xF2/242，JNI true）。
     *
     * @return 若 ledSetMouth 底層的 ioctl 呼叫確實成功則為 true；若驅動程式
     * 忙碌／不可用、ledSetMouth 的 ioctl 本身失敗，或任一者拋出例外（例如
     * libhead_led.so 無法載入時的 UnsatisfiedLinkError），則為 false。
     */
    public boolean apply() {
        try {
            return DirectLedController.setMouth(runTime, breatheSpeedMs, offDurationMs, playDurationMs, effectMode);
        } catch (Throwable t) {
            // 原生／JNI 失敗會在此浮現，而不是讓呼叫端執行緒當掉——與本程式碼庫其餘
            // SDK 呼叫包裝一致的防禦姿態。
            return false;
        }
    }

    /** 關閉嘴部 LED。已確認可用：effectMode=0 落入測試中每個非 1 的值所產生的
     * 同一個「不發光」類別。這不是官方的「關閉」指令——LedControl 或示範 APP
     * 中沒有這樣的常數——它之所以有效，是因為 0 碰巧是眾多不發光的值之一，與
     * 2 和 9 相同。 */
    public static MouthLedData off() {
        return new MouthLedData(Integer.MAX_VALUE, 0, 0, Integer.MAX_VALUE, 0);
    }
}
