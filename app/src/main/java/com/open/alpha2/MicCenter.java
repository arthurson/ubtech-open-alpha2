package com.open.alpha2;

import com.ubtechinc.alpha.hardware.DirectLedController;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Mic 包：持有旗＋搶佔 enforcer、releaseMic、/stream/mic、set_mic 端點、
 * walkie testtone/diagnose/play。
 */
public final class MicCenter {
    private final RobotStub robot;
    private final LedCenter ledCenter;
    private final AudioController audioController;
    private final AudioPlaybackController audioPlaybackController;
    private final XiaozhiBridge.HostState hostState;

    public MicCenter(RobotStub robot, LedCenter ledCenter, AudioController audioController,
            AudioPlaybackController audioPlaybackController, XiaozhiBridge.HostState hostState) {
        this.robot = robot;
        this.ledCenter = ledCenter;
        this.audioController = audioController;
        this.audioPlaybackController = audioPlaybackController;
        this.hostState = hostState;
    }

    /** onDestroy 共用：停搶 mic thread＋清持有旗。 */
    public void shutdownMicHold() {
        stopMicHoldEnforcer();
        micHeldByApp = false;
    }

    /** true = 用戶在 TTS tab 按了「釋放麥克風給 App」，想長期持有 mic 給 app 用，
     *  沒按回「交回麥克風給機器人」之前不算完。見 handleMicStream() finally 段的
     *  用法 - Mic Listen 的 stream 斷開不應該在這個狀態是 true 的時候將 mic
     *  還給機械人，否則「釋放」狀態會被 Mic Listen 的斷線清掉，讓用戶要不斷
     *  重新按「釋放麥克風給 App」。 */
    private volatile boolean micHeldByApp = false;

    /** true = 用戶開了「持續搶 mic」這個選項 (mic card 那顆 checkbox)。和
     *  micHeldByApp 不同 - micHeldByApp 只是記住「現在這個狀態是不是 app 持有」,
     *  這個 flag 是說「就算 firmware 自己內部側面拿回了 (例如 setWakeState
     *  這個 call 本身在 firmware bytecode 裡面會順便觸發 IflytekWakeUp5mic.
     *  startRecording() 這個 side effect - 不是用戶自己按了「交回」), 都要
     *  自動再搶一次回來」。見 micHoldEnforcer 這條背景 thread。 */
    private volatile boolean micHoldEnforced = false;
    private Thread micHoldEnforcerThread;
    // 每個部分都是完整、可獨立解碼的 WAV 檔。此處正確的 MIME 語意是
    // multipart/mixed（而非 x-mixed-replace，後者明確表示「每個部分取代前一
    // 個」——適用於 MJPEG 視訊幀，但不適用於應依序全部播放的音訊區塊），不過
    // 用戶端 JS 仍手動解析邊界，因為使用的是 fetch()＋ReadableStream，而非依
    // 賴任何瀏覽器原生的 multipart 處理。
    private static final String MIC_BOUNDARY = "opensdktestpanelaudio";
    /**
     * 在本應用程式開啟自己的 AudioRecord／AudioTrack 之前，釋放 alpha2services 對共用音訊硬體的佔用。alpha2services 自己的語音／喚醒引擎
     * （IflyteckASR5mic）為了偵測喚醒詞，會持續開著麥克風輸入，
     * 而此硬體的音訊 HAL（AudioHardwareTiny）不支援多個程序同時使用
     * 輸入／輸出串流——已由兩邊的 logcat 確認：麥克風錄音直接失敗，出現「status -38」（AudioPolicyManager：
     * 「startInput failed: other input already started」），而在 alpha2services 自己的音訊管線運作期間，
     * 喇叭播放的 AudioTrack 建構失敗，state=0／STATE_UNINITIALIZED。
     * speech_SetMIC(true) 即是釋放呼叫——true 表示「將麥克風／音訊硬體釋放給本應用程式」（與
     * 
     * 
     * 
     * Speech tab's manual "釋放麥克風給 App" button), not "false".
     *
     * setWakeState() 以非同步方式派送（對 alpha2services 的 AIDL 呼叫，依 logcat 它自己內部會再 sendBroadcast）——它不會阻塞到硬體真正空閒為止。真正避免這個拒絕競態的是這裡的短暫 sleep，而不是單靠呼叫 speech_SetMIC()。
     * itself does a sendBroadcast internally per logcat) - it does not block until the
     * 
     * 
     *
     * 重要副作用（已由 logcat 2026-08-23 工作階段確認）：alpha2services 自己的
     * AlphaMainSeviceImpl 對同一個 setWakeState(true) 呼叫的反應，是在內部廣播
     * LED_ACTION control_type:2（「stop ear led」），把頭部／眼睛 LED
     * 重新關掉——完全不在本應用程式的控制之內，並與瀏覽器剛要求的任何 LED
     * 狀態競爭（例如綠色「聆聽中」提示——見
     * app-mic.js 的 setListenLed()）。視排程而定，這個廣播可能
     * 落在本應用程式自己的 LED 呼叫之前或之後，這就是綠色 LED「有時
     * 亮，有時不亮」的原因——純粹是競態，而非 LED 呼叫本身的程式缺陷。修法在於順序：下方的 setHeadEyeLedLong() 由
     * handleMicStream() 在此方法（及其 sleep）返回「之後」才呼叫，
     * 確保本應用程式的 LED 指令永遠是最後送出的，因此永遠贏得
     * 競態，而不是讓瀏覽器在客戶端派送 speech_SetMIC(true) 的
     * 大約同一時間，自行發出它的 LED 呼叫。
     * same time speech_SetMIC(true) is dispatched from the client side.
     */
    private void releaseMicForAudioIo() {
        robot.speech_SetMIC(true);
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
    /** 持續搶 mic 背景 thread - 見 micHoldEnforced 個 field javadoc。每
     *  MIC_HOLD_ENFORCER_INTERVAL_MS 就重新 call 一次 speech_SetMIC(true),
     *  確保就算 firmware 內部從旁奪回了 mic (例如 setWakeState 本身在
     *  firmware bytecode 裡會順便觸發 IflytekWakeUp5mic.startRecording()
     *  這個 side effect - 見 AIDL_REFERENCE_ALPHA2.md「⚠️ 重要行為」段), app
     *  都會很快搶回來, 不用等用戶自己發現麥克風靜音了才手動再按一次。
     *
     *  用獨立 thread + sleep 而不是靠 handleMicStream() 的 loop, 是因為兩者
     *  用途不同: handleMicStream() 只在有人真的開啟 /stream/mic 才執行, 而
     *  這個 enforcer 是只要用戶在 mic card 開啟了「持續搶佔 mic」開關, 就算沒人
     *  開著 mic stream 也要生效 (例如只想用 TTS, 但不想讓機器人自己的
     *  wake-word 引擎不時搶回支 mic)。 */
    private void startMicHoldEnforcer() {
        if (micHoldEnforcerThread != null) return;
        micHoldEnforced = true;
        micHoldEnforcerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (micHoldEnforced && !Thread.currentThread().isInterrupted()) {
                    // 和 startXiaozhiMicHoldEnforcer() 一樣的原因 (見
                    // 見 SpeechCenter robotTtsSpeaking field javadoc) - 機身 robot-side TTS
                    // 正在播放就跳過這一輪, 不要打斷它。
                    if (micHeldByApp && !hostState.isRobotTtsSpeaking()) {
                        robot.speech_SetMIC(true);
                    }
                    try {
                        Thread.sleep(MainActivity.MIC_HOLD_ENFORCER_INTERVAL_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }, "MicHoldEnforcer");
        micHoldEnforcerThread.start();
    }

    private void stopMicHoldEnforcer() {
        micHoldEnforced = false;
        if (micHoldEnforcerThread != null) {
            micHoldEnforcerThread.interrupt();
            micHoldEnforcerThread = null;
        }
    }
    public void handleMicStream(java.net.Socket socket) throws java.io.IOException {
        releaseMicForAudioIo();
        ledCenter.setHeadEyeLedLong(2, 9); // 綠燈長開 - 正在聽機器人說話, 一定要在上面那行之後才呼叫,
                                 // 見 releaseMicForAudioIo() javadoc 解釋為何順序很重要

        AudioController.StartResult started = audioController.start(5000);
        java.io.OutputStream out = socket.getOutputStream();
        if (started.error != null) {
            byte[] msg = ("Mic unavailable: " + started.error).getBytes(StandardCharsets.UTF_8);
            try {
                out.write(("HTTP/1.1 503 Service Unavailable\r\nContent-Length: " + msg.length
                        + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(msg);
                out.flush();
            } finally {
                // 早退不經下面 finally——這裡補關剛才著的綠燈，不是會長亮不關（寫失敗拋例外都要關）。
                DirectLedController.stopHead5Mic();
                DirectLedController.stopEye5Mic();
            }
            return;
        }


        // 容量為 2，而不是相機的 1：音訊區塊必須全部依序送達（丟掉一個會產生可聞
        // 的空隙／雜音，不像被跳過的視訊幀幾乎察覺不到），因此這個佇列吸收一點抖
        // 動，而不是直接丟棄。刻意保持很短（在 CHUNK_MS=500 時約 1 秒），因為這
        // 是要讓人感覺像即時對講機——大的緩衝區會以流暢度換掉回應性，而且若用戶端
        // 落後到這種程度，就表示已有問題（連線死掉、GC 暫停），此時再多緩衝只會
        // 增加延遲，卻無法修好底層的停滯。
        final java.util.concurrent.ArrayBlockingQueue<AudioController.Chunk> queue =
                new java.util.concurrent.ArrayBlockingQueue<>(2);
        AudioController.ChunkListener listener = new AudioController.ChunkListener() {
            @Override
            public void onChunk(AudioController.Chunk chunk) {
                if (!queue.offer(chunk)) {
                    queue.poll(); // 丟棄最舊的以騰出空間，維持區塊順序
                    queue.offer(chunk);
                }
            }
        };
        audioController.subscribe(listener);
        try {
            // header 要喺 try 內寫：寫失敗（瀏覽器快速切換／中止連線）都要行 finally 的 cleanup，
            // 否則相機／麥克風（＋綠燈、喚醒詞被停）會一直開住。
            out.write(("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: multipart/mixed; boundary=" + MIC_BOUNDARY + "\r\n"
                    + "Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n"
                    + "Access-Control-Allow-Origin: *\r\n"
                    + "Connection: close\r\n"
                    + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            while (true) {
                AudioController.Chunk chunk;
                try {
                    // 靜音不自動斷開。stream connection 本身斷了
                    // (使用者關掉瀏覽器分頁/收起 tab) 會由下面 out.write() 拋出
                    // IOException 讓 loop 自然跳出, 不用靠這裡的逾時判斷。
                    //
                    // Trade-off: 如果 AudioController.readLoop() 本身真的故障
                    // (AudioRecord.read() 持續讀錯, 見 AudioController 那邊 n<0
                    // 那段), readLoop() 會自己 release 掉 AudioRecord 並停止, 但
                    // 不會再有新 chunk 送進來, 這裡的 take() 會永久阻塞, 這條 HTTP
                    // thread 唯一釋放方法是使用者自己在瀏覽器裡按「停止聽」
                    // (讓 fetch abort, socket close, out.write() 才會拋出 IOException
                    // 讓 loop 跳出)。這是刻意換來的代價 - 為了完全消除「靜音
                    // 就自動還機」這個不想要的行為, 不會再有任何逾時自動釋放。
                    chunk = queue.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                out.write(("--" + MIC_BOUNDARY + "\r\n"
                        + "Content-Type: audio/wav\r\n"
                        + "Content-Length: " + chunk.wav.length + "\r\n"
                        + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(chunk.wav);
                out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            }
        } finally {
            audioController.unsubscribe(listener);
            boolean wasLastListener = audioController.hasNoListeners();
            audioController.stopIfIdle();
            if (wasLastListener) {
                // 既然沒有人在收聽麥克風串流，就把麥克風還給 alpha2services 自己的喚醒詞引擎——否則語音喚醒會一直悄悄保持停用，直到有人到語音分頁手動重新啟用，與過去需要手動啟用時相同。
                // 
                // 
                // 
                // false =「交還麥克風給機器人」（交回給機器人），與 app-speech.js 中的
                // setMic(false) 一致——true 則相反，即「釋放給應用程式」。
                //
                // 例外: 如果使用者在 TTS tab 按了「釋放麥克風給 App」(micHeldByApp),
                // 就代表他想長期由 app 持有 mic - 這個 stream 斷開 (背景化分頁/
                // 網路短暫中斷都會觸發這個 finally) 不應該把 mic 悄悄還給機器人,
                // 否則個「釋放」狀態就會被這裡無聲覆蓋, 要使用者自己再按一次先頂得住。
                if (!micHeldByApp) {
                    robot.speech_SetMIC(false);
                }
                // 安全網：也在這裡把綠色「聆聽中」LED 關回去，而不是只依賴
                // 瀏覽器的 stopMicListen() 送出 preset=stop——
                // 若這條串流連線只是斷掉（分頁轉入背景、網路
                // 瞬斷、瀏覽器關閉），而不是經由按鈕停止，
                // 瀏覽器端的呼叫就不會發生，LED 否則會
                // 無限期一直亮著。pure-direct：經 JNI 直關。
                DirectLedController.stopHead5Mic();
                DirectLedController.stopEye5Mic();
            }
        }
    }
    /** setMic／setMicKeepHeld 共用尾巴：廣播＋回 mic 狀態（之前兩份逐字一樣）。 */
    private HttpServer.ApiResponse micStateResponse() {
        EventBus.get().publish("mic_state",
                "{\"held\":" + micHeldByApp + ",\"keepHeld\":" + micHoldEnforced + "}");
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"held\":" + micHeldByApp
                + ",\"keepHeld\":" + micHoldEnforced + "}");
    }
    public HttpServer.ApiResponse setMic(Map<String, String> query) {
        boolean wake = ApiValidator.requireBoolean(query, "wake");
        robot.speech_SetMIC(wake);
        // 記住這個狀態, 讓 handleMicStream() 斷線時知道用戶是否透過 TTS
        // tab 主動要求長期持有 mic - 見 micHeldByApp 的 field javadoc。
        micHeldByApp = wake;
        // 用戶手動交還給機器人 (wake=false) 就自動關閉「持續搶佔 mic」,
        // 不然 enforcer 兩秒之後又會把 mic 搶回來, 用戶的「交還」動作
        // 會看起來像沒效果一樣, 很令人困惑。
        if (!wake && micHoldEnforced) {
            stopMicHoldEnforcer();
        }
        return micStateResponse();
    }
    public HttpServer.ApiResponse setMicKeepHeld(Map<String, String> query) {
        boolean keep = ApiValidator.requireBoolean(query, "keep");
        if (keep) {
            startMicHoldEnforcer();
        } else {
            stopMicHoldEnforcer();
        }
        return micStateResponse();
    }
    // -- 對講機：瀏覽器麥克風 -> 機器人喇叭的測試端點。
    public HttpServer.ApiResponse testTone() {
        releaseMicForAudioIo();
        AudioPlaybackController.StartResult result =
                audioPlaybackController.playTestTone(3000);
        if (result.error != null) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\""
                    + MainActivity.jsonSafe(result.error) + "\"}");
        }
        return HttpServer.ApiResponse.okTrue();
    }
    public HttpServer.ApiResponse diagnoseAudio() {
        releaseMicForAudioIo();
        String sweep = audioPlaybackController.diagnoseAudioTrack(10000);
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"results\":\""
                + MainActivity.jsonSafe(sweep).replace("\n", "\\n") + "\"}");
    }
    public HttpServer.ApiResponse playStart() {
        releaseMicForAudioIo();
        AudioPlaybackController.StartResult result = audioPlaybackController.start(3000);
        if (result.error != null) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\""
                    + MainActivity.jsonSafe(result.error) + "\"}");
        }
        return HttpServer.ApiResponse.okTrue();
    }
    public HttpServer.ApiResponse playStop() {
        audioPlaybackController.stop();
        return HttpServer.ApiResponse.okTrue();
    }
}



