package com.open.alpha2;

import java.util.Map;

/**
 * TTS orchestration 包：speech/tts＋speech/stop＋0x5e 總停鍵共用的 stopAllSpeech。
 *
 * mic 路設計（碰 mic 所以要講清楚）：
 * - MicCenter 與 XiaozhiBridge 兩條 mic-hold enforcer 繼續經
 *   XiaozhiBridge.HostState.isRobotTtsSpeaking() 讀旗——不改它們 ctor
 *   （兩條 enforcer 已 E2E 驗過後開者得，不動接線）。
 * - MainActivity 繼續做 HostState 提供者，TTS 兩法
 *   （isRobotTtsSpeaking/getLastSpeechStopAtMs）轉交這裡（null-guard：
 *   onCreate 同一 thread 先後建構，enforcer 未起，預設 false/0 安全）。
 * - 這樣 SpeechCenter→XiaozhiBridge 是單向（經 stopSpeechPlayback 停小智那條
 *   管道），XiaozhiBridge→SpeechCenter 不經 ctor（經 MainActivity delegate），
 *   無循環依賴。sonar 四法將來由 SonarCenter 收到，到時 HostState 再拆。
 *
 * 現狀備註：
 * - nuance/iflytek 不再用 (機身無 alpha2services), requireSpeechEngine() 只准 "android",
 *   handleSpeechTts() 恆行 android 一條路。
 * - robotTtsSpeaking 現在恆 false；flag 機制
 *   本身保留不刪——兩條 mic-hold enforcer 仍然正在讀這個 flag, 將來如果直驅 TTS
 *   接上要用回。
 * - XiaozhiBridge 內兩個 gap 引用（speakActivationCode/self.robot.speak MCP
 *   tool）繼續留在那邊，const 經這裡
 *   （SpeechCenter.STOP_TO_TTS_MIN_GAP_MS），時戳經 HostState 讀。
 */
public final class SpeechCenter implements ApiDispatcher.Host, GestureCenter.Host {

    // speech/stop -> speech/tts 競態防護。
    //
    // speech_StopTTS()（AIDL onStopPlay）是發出即不管：呼叫在
    // binder 交易排入佇列後便立即返回，但機器人端的音訊
    // 拆除（拆掉目前的 Nuance/iFlytek 播放工作階段）是在
    // 那之後非同步進行的。若 speech/tts 在該
    // 拆除仍在進行時啟動新的 TTS 工作階段，Nuance 的 SpeakerPlayerSink 可能拋出
    // IllegalStateException，使 TTS 工作階段一直失效，直到機器人重新開機。
    //
    // 修法：記錄最近一次 speech/stop 的時間，並讓 speech/tts
    // 阻塞（僅在 HTTP 工作執行緒上——安全，因為 HttpServer 使用
    // newCachedThreadPool，因此絕不會卡住其他請求），直到至少
    // 距該次 stop 經過 STOP_TO_TTS_MIN_GAP_MS。測試中 400ms 的餘裕足以
    // 讓拆除完成，又不致長到讓一般
    // 「先停止再說話」的流程感覺像 UI 卡住。
    static final long STOP_TO_TTS_MIN_GAP_MS = 400;
    private volatile long lastSpeechStopAtMs = 0L;
    // 追蹤機身 robot-side TTS (nuance/iflytek, 經 robot.speech_startTTS() 走)
    // 現在是不是正在播 - 由 startXiaozhiMicHoldEnforcer()/startMicHoldEnforcer()
    // 用來決定要不要跳過這一輪 speech_SetMIC(true)。背景: 兩條 mic-hold
    // enforcer thread 每 MIC_HOLD_ENFORCER_INTERVAL_MS (2 秒) 就會無條件搶一次
    // mic, 一句超過 2 秒才讀完的句子播到一半就被 speech_SetMIC(true) 打斷
    // (真機 logcat 見過 "ttsGenerationFinished ... success = false" 接著立刻
    // "setWakeState onWake:true") - Android system TTS 不經這個 AIDL 通道,
    // 不會撞到, 所以之前只有 iflytek/nuance 斷斷續續, android 沒事。
    private volatile boolean robotTtsSpeaking = false;

    private final TtsCenter ttsCenter;
    private final VoskController vosk; // 可 null：API 19 機起不到 Vosk（見 MainActivity.onCreate 熔斷）
    private final XiaozhiBridge xiaozhiBridge; // 經 stopSpeechPlayback() 停小智那條播放管道

    public SpeechCenter(TtsCenter ttsCenter, VoskController vosk,
            XiaozhiBridge xiaozhiBridge) {
        this.ttsCenter = ttsCenter;
        this.vosk = vosk;
        this.xiaozhiBridge = xiaozhiBridge;
    }

    /** XiaozhiBridge.HostState 轉交用：enforcer 正在讀正在播旗。 */
    public boolean isRobotTtsSpeaking() { return robotTtsSpeaking; }

    /** XiaozhiBridge.HostState 轉交用：gap 計時讀上次 stop。 */
    public long getLastSpeechStopAtMs() { return lastSpeechStopAtMs; }

    /** 停止「小智說話/回覆」這一種播放 - 共用 method, 供
     *  handleApi() 的 "speech/stop" HTTP endpoint 和 onGestureCode() 的 0x5e
     *  (雙鍵齊按, 也就是「94 鍵」) 一起使用。停止 Android TTS 和小智語音回覆
     *  的音訊 (XiaozhiAudioController, WebSocket 收 Opus frame -> 解碼 ->
     *  AudioTrack, 詳見 XiaozhiAudioController.onIncomingOpusFrame()/
     *  stopPlayback() 的 javadoc) - 互相獨立的播放管道, 停一條不會連帶讓另一條
     *  也停。機身本地 TTS (Nuance/iflytek) 已隨 alpha2services 移除，無東西要停。 */
    public void stopAllSpeechPlayback() {
        lastSpeechStopAtMs = System.currentTimeMillis();
        robotTtsSpeaking = false; // 見 robotTtsSpeaking field javadoc - 手動/總停鍵停止時都要立即放行 mic enforcer
        ttsCenter.stop();
        // 手動全部停止都要 resume Vosk（UtteranceProgressListener
        // 的 onDone 不一定會來）。
        if (vosk != null) {
            try {
                vosk.setPaused(false);
            } catch (Throwable ignore) {
            }
        }
        xiaozhiBridge.stopSpeechPlayback();
        LedCenter.stopMouthLedForTts();
    }

    // -- ApiDispatcher.Host (speech/tts、speech/stop) --
    // engine 恆是 "android" (requireSpeechEngine() 只准 "android")。
    @Override public HttpServer.ApiResponse handleSpeechTts(Map<String, String> query) {
        String text = ApiValidator.require(query, "text");
        ApiValidator.requireSpeechEngine(query); // 保留做 validation (未來若加回其他 engine 值時仍要驗)
        // pitch／rate 可選 (0.5–2.0)，無帶＝speech/tts_prosody 預設值。
        Float pitch = ApiValidator.optionalTtsProsody(query, "pitch");
        Float rate = ApiValidator.optionalTtsProsody(query, "rate");
        String ttsErr = ttsCenter.speakPanelTts(text, ApiValidator.optional(query, "lang", ""),
                ApiValidator.optional(query, "voice", ""), pitch, rate);
        if (ttsErr != null) return HttpServer.ApiResponse.error(ttsErr);
        return HttpServer.ApiResponse.okTrue();
    }

    @Override public HttpServer.ApiResponse handleSpeechStop() {
        stopAllSpeechPlayback();
        return MainActivity.codeResponse(UbxErrorCode.API_ERROR_CODE.API_ERROR_SUCCEED);
    }

    // -- GestureCenter.Host (0x5e 總停鍵)：經 stopAllSpeechPlayback（TTS orchestration）。 --
    @Override public void stopAllSpeech() { stopAllSpeechPlayback(); }
}



