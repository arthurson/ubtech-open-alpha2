package com.open.alpha2;

/**
 * 不可變快照，記錄小智（XiaoZhi）OTA／裝置啟用流程目前進行到哪裡
 * ——該流程實際做什麼及原因，見 XiaozhiOtaClient 的類別 javadoc。
 * MainActivity 的背景啟用執行緒在每次階段轉換時發布新的快照；
 * 瀏覽器輪詢「xiaozhi/activation_status」來反映它（此處沒有
 * 推送通道——刻意不使用 EventBus／WebSocket，因為
 * 啟用流程發生在任何小智 WebSocket 工作階段存在「之前」，沒有東西可供推送，
 * 而重用通用的機器人事件 WebSocket 會把
 * 一個不相關的關注點纏進去）。
 */
public final class XiaozhiActivationStatus {
    public enum Stage {
        IDLE,             // 尚無進行中或已完成的啟用嘗試
        CHECKING,         // checkVersion() HTTP 呼叫進行中
        AWAITING_CODE,    // 裝置已念出／顯示驗證碼，等待
                           // 使用者在 xiaozhi.me 輸入
        POLLING,          // （從使用者角度看與 AWAITING_CODE 相同——
                           // 僅為日誌／除錯清晰而保留為獨立階段，兩者在 UI 中
                           // 呈現完全相同）
        CONNECTING,        // 啟用已確認，現在開啟 XiaozhiClient WebSocket
        CONNECTED,         // 已完全連線，可以聊天
        ERROR
    }

    public final Stage stage;
    public final String activationCode;   // 於 AWAITING_CODE/POLLING 期間設定
    public final String activationMessage; // 伺服器提供的給人看的提示（若有）
    public final String errorMessage;      // 於 ERROR 期間設定
    public final String sessionId;         // 於 CONNECTED 期間設定

    private XiaozhiActivationStatus(Stage stage, String activationCode, String activationMessage,
                                     String errorMessage, String sessionId) {
        this.stage = stage;
        this.activationCode = activationCode;
        this.activationMessage = activationMessage;
        this.errorMessage = errorMessage;
        this.sessionId = sessionId;
    }

    public static XiaozhiActivationStatus idle() {
        return new XiaozhiActivationStatus(Stage.IDLE, null, null, null, null);
    }

    public static XiaozhiActivationStatus checking() {
        return new XiaozhiActivationStatus(Stage.CHECKING, null, null, null, null);
    }

    public static XiaozhiActivationStatus awaitingCode(String code, String message) {
        return new XiaozhiActivationStatus(Stage.AWAITING_CODE, code, message, null, null);
    }

    public static XiaozhiActivationStatus polling(String code, String message) {
        return new XiaozhiActivationStatus(Stage.POLLING, code, message, null, null);
    }

    public static XiaozhiActivationStatus connecting() {
        return new XiaozhiActivationStatus(Stage.CONNECTING, null, null, null, null);
    }

    public static XiaozhiActivationStatus connected(String sessionId) {
        return new XiaozhiActivationStatus(Stage.CONNECTED, null, null, null, sessionId);
    }

    public static XiaozhiActivationStatus error(String message) {
        return new XiaozhiActivationStatus(Stage.ERROR, null, null, message, null);
    }

    /** 瀏覽器讀取的 JSON「stage」欄位所用的小寫傳輸格式名稱。 */
    public String stageJson() {
        return stage.name().toLowerCase(java.util.Locale.US);
    }
}
