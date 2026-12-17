package com.open.alpha2;

import android.os.Build;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;


/**
 * 手工實作的 RFC 6455 WebSocket「用戶端」，與官方小智（XiaoZhi）
 * 雲端服務（xiaozhi.me）通訊——是 {@link WebSocketServer} 的鏡像角色，後者
 * 只接受來自瀏覽器控制面板的連入連線。此類別
 * 則是向遠端伺服器「撥出」連線。
 *
 * Protocol reference: https://github.com/78/xiaozhi-esp32/blob/main/docs/websocket.md
 * and https://github.com/78/xiaozhi-esp32/blob/main/docs/mcp-protocol.md - this project
 * 沒有 ESP32 硬體，但「裝置」與 xiaozhi.me 之間的線上協定
 * 與傳輸方式無關，因此這台機器人可直接扮演「裝置」角色來使用它。
 *
 * 第一階段範圍：僅實作協定中 JSON 文字幀的部分——
 * 握手（「hello」），以及將 STT/LLM/TTS/MCP/system/alert 訊息分派到
 * {@link EventBus}。刻意「尚未」傳送／接收二進位 Opus 音訊幀
 * (see isAudioSupported()/XiaozhiController's "supported" endpoint).
 *
 * 符合本程式碼庫零第三方相依的政策：只使用 java.net.Socket +
 * javax.net.ssl（兩者皆屬 Android 框架）與 org.json（隨附於
 * Android). No OkHttp/Java-WebSocket/etc.
 */
public class XiaozhiClient {
    private static final String TAG = "XiaozhiClient";
    private static final int PROTOCOL_VERSION = 1;
    private static final int HELLO_TIMEOUT_MS = 10_000;

    /** 隨著訊息到達／狀態變更，以這些類型推送到 {@link EventBus}。 */
    public static final String EVT_STATE = "xiaozhi_state";     // connecting/connected/disconnected/error
    public static final String EVT_STT = "xiaozhi_stt";
    public static final String EVT_LLM = "xiaozhi_llm";
    public static final String EVT_TTS = "xiaozhi_tts";
    public static final String EVT_MCP = "xiaozhi_mcp";
    public static final String EVT_SYSTEM = "xiaozhi_system";
    public static final String EVT_ALERT = "xiaozhi_alert";
    public static final String EVT_CUSTOM = "xiaozhi_custom";

    /** 由擁有 AIDL 機器人後端的對象實作，使傳入的 MCP tools/list 與
     * tools/call 請求可在 XiaozhiClient 本身完全不知道 Alpha2RobotApi／
     * LynxRobotApi 的情況下獲得回應。由 MainActivity 接線。 */
    public interface McpBridge {
        /** 回傳 tools/list 請求的 JSON-RPC 2.0「result」物件（作為 JSONObject）。
         * XiaozhiClient 自己會將它包進信封並加上 session_id。 */
        JSONObject listTools() throws JSONException;

        /** 執行一次工具呼叫，並回傳 JSON-RPC 2.0「result」物件（content／isError
         * 形狀，見 mcp-protocol.md）。對於「工具失敗」不得拋出例外——請改以
         * isError 編碼失敗；在此拋出會變成 JSON-RPC「error」信封，留給協定層級的
         * 問題使用。 */
        JSONObject callTool(String name, JSONObject arguments) throws JSONException;
    }

    /** 第二階段：由 MainActivity 實作（由 XiaozhiAudioController 支撐），使
     * XiaozhiClient 能在完全不知道 AudioRecord／AudioTrack／Opus JNI 層的情
     * 況下交出傳入的 Opus 二進位幀——對應上方 McpBridge 的委派模式。在讀取迴
     * 圈執行緒上呼叫；不得阻塞。 */
    public interface AudioSink {
        void onIncomingOpusFrame(byte[] opusData);
    }

    /** 第四階段（小智常開／auto 模式）：通知 MainActivity 每一次伺服器->裝置的 TTS
     *  狀態轉換（「start」／「stop」／「sentence_start」），使其能實作
     *  xiaozhi-esp32 自家韌體在本地做的「自動接續」行為——見
     *  websocket.md's "Speaking -> Idle" transition: "Server sends
     *  {"type":"tts","state":"stop"}。啟用自動接續時，裝置
     *  會轉回聆聽狀態；否則回到閒置。」這個決定是
     *  在「裝置端」做的，而不是由伺服器決定，因此這台機器人必須自己複製它：
     *  當 auto 模式開啟且 TTS 結束時，重新發出 mic/start，使對話
     *  持續進行，而不需要使用者再次按麥克風按鈕。在
     *  讀取迴圈執行緒上呼叫；不得阻塞。stateValue 是原始的「state」字串
     *  ("start"/"stop"/"sentence_start"). */
    public interface TtsStateListener {
        void onTtsState(String stateValue);
    }

    /** 當讀取迴圈因「非預期」斷線而結束時觸發——也就是與下方已會觸發 EVT_STATE
     * 「disconnected」／「connection lost」發布的相同條件（見 readLoop() 的
     * finally 區塊中的「wasOpen」檢查），只是同時以直接回呼的方式公開，使
     * MainActivity 無須另外訂閱 EventBus 並比對其 JSON 樣式，就能驅動重新連
     * 線。使用者主動的 disconnect() 不會呼叫它——見 disconnect() 自己在此觸發
     * 之前的提早離開。在讀取迴圈執行緒上呼叫；不得阻塞。 */
    public interface DisconnectListener {
        void onUnexpectedDisconnect();
    }

    private final String deviceId;
    private final String clientId;
    private final AtomicBoolean connecting = new AtomicBoolean(false);

    private volatile McpBridge mcpBridge;
    private volatile AudioSink audioSink;
    private volatile TtsStateListener ttsStateListener;
    private volatile DisconnectListener disconnectListener;
    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile String sessionId;
    private volatile boolean open = false;

    // initialize params.capabilities.vision (見 mcp-protocol.md + mcp_server.cc
    // ParseCapabilities): 後端話給 device 知相片上傳去邊 (http URL + token)。
    // take_photo 不是 inline 回傳，而是 POST multipart 去這個 URL
    // (見 esp32_camera.cc Explain)，server 才會計入 vision 做描述。
    private volatile String visionUrl;
    private volatile String visionToken;

    public String getVisionUrl() {
        return visionUrl;
    }

    public String getVisionToken() {
        return visionToken;
    }

    public String getDeviceId() {
        return deviceId;
    }

    public String getClientId() {
        return clientId;
    }

    public XiaozhiClient(String deviceId) {
        this.deviceId = deviceId;
        // Client-Id 必須在單一程序生命週期內跨重新連線保持不變，但協定文件將其視
        // 為「NVS 被清除或韌體重新燒錄時重設」——這台機器人沒有對應 NVS 的東西，
        // 因此每個 XiaozhiClient 實例（即每次應用程式程序啟動）一個全新 UUID 是
        // 最接近的類比。
        this.clientId = UUID.randomUUID().toString();
    }

    public void setMcpBridge(McpBridge bridge) {
        this.mcpBridge = bridge;
    }

    public void setAudioSink(AudioSink sink) {
        this.audioSink = sink;
    }

    public void setTtsStateListener(TtsStateListener listener) {
        this.ttsStateListener = listener;
    }

    public void setDisconnectListener(DisconnectListener listener) {
        this.disconnectListener = listener;
    }

    public boolean isOpen() {
        return open;
    }

    public String getSessionId() {
        return sessionId;
    }

    /** 此功能音訊（Opus）那一半的執行期能力檢查，放在這裡而不是 MainActivity，
     * 使「/api/xiaozhi/supported」端點與任何未來的音訊路徑程式碼都防範完全相
     * 同的條件。目前廣泛流通的 libopus NDK 建置（例如
     * theeasiestway/android-opus-codec）目標的最低執行期為 API 21（Lollipop）
     * 或更新——見 NDK r23+ 發行說明，其已完全移除 KitKat（API 19/20）支援。本
     * 應用程式的 minSdkVersion 維持 19，所以仍可在 Android 4.4 硬體上「安裝」，
     * 但依賴 Opus 的音訊工作階段在 API 21 以下甚至不得嘗試載入原生函式庫，否
     * 則有 UnsatisfiedLinkError／dlopen 失敗的風險，而不是乾淨的「不支援」回
     * 應。純文字的小智聊天（此第一階段用戶端）沒有這種限制——它只是透過普通
     * socket 的純 Java／JSON。 */
    public static boolean isAudioSupported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP;
    }

    /**
     * 開啟連線：TCP/TLS 連線、HTTP Upgrade 握手、送出「hello」、等待伺服器的
     * 「hello」回覆，然後交給背景讀取迴圈。一旦握手成功或失敗／逾時就返回——
     * 呼叫端會得到明確的已連線／未連線答案，而不是對著虛空送出。
     *
     * @param wsUrl        例如「wss://api.xiaozhi.me/v1/」——官方控制台
     * （https://xiaozhi.me/console/）會顯示某個裝置註冊確切的端點與權杖。
     *
     * @param accessToken  以「Authorization: Bearer <token>」送出。
     */
    public synchronized void connect(String wsUrl, String accessToken) throws IOException {
        if (open) {
            throw new IOException("already connected (call disconnect() first)");
        }
        if (!connecting.compareAndSet(false, true)) {
            throw new IOException("connect already in progress");
        }
        try {
            EventBus.get().publish(EVT_STATE, "{\"state\":\"connecting\"}");
            ParsedUrl url = ParsedUrl.parse(wsUrl);

            NetLog.out("xiaozhi-ws", wsUrl);
            Socket rawSocket = new Socket(url.host, url.port);
            socket = rawSocket; // 先登記，TLS 包裝失敗時 closeQuietly() 先關得到
            rawSocket.setTcpNoDelay(true);
            if (url.secure) {
                // 用 XiaozhiTrustAllSsl 的 factory 代替
                // SSLSocketFactory.getDefault() - 後者跟系統 CA store, 在部分
                // Android 5.1 (API 22) 機上會撞
                // java.security.cert.CertPathValidatorException: Trust anchor
                // for certification path not found (詳見 XiaozhiTrustAllSsl
                // 的 class javadoc)。
                socket = XiaozhiTrustAllSsl.getTrustAllSocketFactory()
                        .createSocket(rawSocket, url.host, url.port, true);
            } else {
                socket = rawSocket;
            }

            String wsKey = generateWebSocketKey();
            OutputStream rawOut = socket.getOutputStream();
            InputStream rawIn = socket.getInputStream();

            String request = "GET " + url.pathAndQuery + " HTTP/1.1\r\n"
                    + "Host: " + url.host + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "Authorization: Bearer " + accessToken + "\r\n"
                    + "Protocol-Version: " + PROTOCOL_VERSION + "\r\n"
                    + "Device-Id: " + deviceId + "\r\n"
                    + "Client-Id: " + clientId + "\r\n"
                    + "\r\n";
            rawOut.write(request.getBytes(StandardCharsets.UTF_8));
            rawOut.flush();

            readHttpUpgradeResponse(rawIn, wsKey);
            out = rawOut;
            open = true;

            sendJson(buildHelloMessage());

            // 阻塞呼叫端，直到伺服器自己的「hello」到達（或逾時），與 xiaozhi-esp32
            // 裝置韌體使用的契約相同（預設 10 秒）——見 websocket.md「If no valid
            // hello arrives within the timeout ... the connection is considered
            // failed」。此點之後的一切（STT/LLM/TTS/MCP 分派）都在讀取迴圈執行緒上非
            // 同步發生。
            final Object helloLock = new Object();
            final boolean[] helloReceived = {false};
            final String[] helloError = {null};

            Thread readThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    readLoop(rawIn, helloLock, helloReceived, helloError);
                }
            }, "XiaozhiClient-read");
            readThread.setDaemon(true);

            // 在啟動讀取執行緒與最初的 wait() 呼叫兩者期間都持有 helloLock，可封閉一
            // 個競態：讀取執行緒可能在此執行緒還沒走到 wait() 之「前」就收到伺服器的
            // hello 並呼叫 notifyAll()——沒人在等待時的 notify 就單純遺失了，否則會讓
            // 此執行緒即使 hello 其實及時到達，仍阻塞滿整個 HELLO_TIMEOUT_MS。對條件
            // 進行迴圈（而非單一 if＋wait）也額外防範偽喚醒，wait() 被允許在沒有真正
            // notify 的情況下產生這種喚醒。
            synchronized (helloLock) {
                readThread.start();
                long deadline = System.currentTimeMillis() + HELLO_TIMEOUT_MS;
                while (!helloReceived[0] && helloError[0] == null) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) break;
                    try {
                        helloLock.wait(remaining);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            if (!helloReceived[0]) {
                closeQuietly();
                String reason = helloError[0] != null ? helloError[0] : "timed out waiting for server hello";
                EventBus.get().publish(EVT_STATE, "{\"state\":\"error\",\"message\":\"" + jsonEscape(reason) + "\"}");
                throw new IOException(reason);
            }

            EventBus.get().publish(EVT_STATE, "{\"state\":\"connected\",\"sessionId\":\""
                    + jsonEscape(String.valueOf(sessionId)) + "\"}");
            Log.i(TAG, "Connected, session_id=" + sessionId);
        } catch (IOException e) {
            closeQuietly();
            EventBus.get().publish(EVT_STATE, "{\"state\":\"error\",\"message\":\"" + jsonEscape(e.getMessage()) + "\"}");
            throw e;
        } finally {
            connecting.set(false);
        }
    }

    public synchronized void disconnect() {
        if (!open) return;
        try {
            sendCloseFrame();
        } catch (IOException ignored) {
        }
        closeQuietly();
        EventBus.get().publish(EVT_STATE, "{\"state\":\"disconnected\"}");
    }

    /** 傳送一則已是有效 JSON 的裝置->伺服器文字訊息（由呼叫端以 org.json 建構）。
     * 內部（hello）與 MainActivity 為瀏覽器 UI 觸發的「listen」／「abort」控
     * 制訊息都會使用。 */
    public void sendJson(JSONObject msg) throws IOException {
        OutputStream o = out;
        if (o == null || !open) {
            throw new IOException("not connected");
        }
        // "listen"/"abort" 這類控制訊息量很少 (每次對話一兩個), 不會 flood log。
        Log.i(TAG, "Sending: " + msg.toString());
        byte[] payload = msg.toString().getBytes(StandardCharsets.UTF_8);
        sendFrame(o, (byte) 0x1, payload); // 文字幀，已遮罩（用戶端->伺服器的要求）
    }

    /** 第二階段：傳送一個裝置->伺服器的二進位（Opus）音訊幀——由
     * XiaozhiAudioController 的擷取執行緒經 EncodedFrameSink 回呼呼叫，而不
     * 是從讀取迴圈執行緒，因此 sendFrame() 自己的 synchronized 區塊（見下方
     * 幀 I/O 段落）才是使它能安全地與從 HTTP 請求執行緒並行發生的 sendJson()
     * 呼叫（例如在說話途中到達、由瀏覽器觸發的「listen stop」）交錯的關鍵。 */
    public void sendAudioFrame(byte[] opusData) throws IOException {
        OutputStream o = out;
        if (o == null || !open) {
            throw new IOException("not connected");
        }
        sendFrame(o, (byte) 0x2, opusData); // 二進位幀，已遮罩
    }

    /** 告知伺服器裝置即將開始串流麥克風音訊——在伺服器把傳入的二進位幀視為新的
     * 一段話而不是零散資料之前，這是必要的（見 websocket.md 的「listen」訊息）。
     *
     *  用 mode="auto": 根據 websocket.md 6.3 節 auto-mode state diagram 和
     *  第 9 節 example message flow: 送了 listen start 之後 device 只管
     *  streaming binary Opus frames, 完全不用自己送 listen stop - server 側自己做
     *  VAD (語音活動偵測), 偵測到一句話完了就自動觸發 STT 並送回 stt/llm/tts 訊息,
     *  完事之後還會自動由 kDeviceStateSpeaking 轉回 kDeviceStateListening (若
     *  auto-continue), 這才是最貼近這台機「不用按鍵、開了那個 toggle 就可以持續
     *  對話」這個用戶體驗的正確 mode。
     *  (manual mode 是設計給「按住鍵才錄、放手就立刻送 listen stop」用的，
     *  無自動斷句，不合這裡。) */
    public void sendListenStart() throws IOException {
        sendListenControl("start", "auto");
    }

    public void sendListenStop() throws IOException {
        sendListenControl("stop", null);
    }

    /** 第四階段（文字輸入）：將一段輸入的文字當作已辨識的
     *  語句傳送，使用來自下列文件的裝置->伺服器「Wake Word Detected」訊息形狀
     *  websocket.md section 4.1 #4 - {"type":"listen","state":"detect","text":"..."}.
     *
     *  這是刻意對協定的轉用，而不是有文件記載的文字輸入通道：
     *  官方協定沒有專用的「輸入問題」訊息。「detect」的規格是
     *  供裝置的「本地」喚醒詞引擎在伺服器接手之前回報它聽到什麼：
     *  {@code https://github.com/78/xiaozhi-esp32/blob/main/docs/websocket.md}
     *  第 4.1 節 #4 將它記載為「Sent by the device when the local wake word
     *  detector fires」，並附帶一個帶有自由文字（「Hi XiaoZhi」）的範例。
     *
     *  長文字要帶 "source":"text" (非官方文檔欄位, 第三方實作有):
     *  server 用它分辨 wake-word 短句定打字完整句, 無就會套「應該好短」驗證
     *  ("detect is only for wake words")。
     *
     *  完整格式還要帶 "session_id" (與 sendMcpEnvelope() pattern,
     *  sessionId 由 hello 拿到): 無會被當匿名事件跌回預設驗證規則。 */
    public void sendListenDetectText(String text) throws IOException {
        try {
            JSONObject msg = new JSONObject();
            if (sessionId != null) msg.put("session_id", sessionId);
            msg.put("type", "listen");
            msg.put("state", "detect");
            msg.put("text", text);
            msg.put("source", "text");
            sendJson(msg);
        } catch (JSONException e) {
            throw new IOException("failed to build listen-detect message", e);
        }
    }

    /** listen 三件套共用裝配（start/stop/detect-text 除外各自加料）。 */
    private void sendListenControl(String state, String mode) throws IOException {
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "listen");
            msg.put("state", state);
            if (mode != null) msg.put("mode", mode);
            sendJson(msg);
        } catch (JSONException e) {
            throw new IOException("failed to build listen-" + state + " message", e);
        }
    }

    // ---------------- 握手 ----------------

    /** 建構裝置->伺服器的「hello」握手訊息。宣告為拋出 IOException（而非
     * JSONException），即使 JSONObject.put() 理論上可能拋出的 JSONException
     * 在實務上從不會發生——這裡每個鍵／值都是寫死的字面值，而不是從不受信任的
     * 輸入解析而來——因此呼叫端對 JSONException 與任何其他連線階段的
     * IOException 沒有任何有意義的差別處理方式。 */
    private JSONObject buildHelloMessage() throws IOException {
        try {
            JSONObject hello = new JSONObject();
            hello.put("type", "hello");
            hello.put("version", PROTOCOL_VERSION);
            // "response_mode":"auto" (官方 websocket.md 無文檔, 但實測行得通的
            // 第三方實作有帶；server 可能用它判斷 device 是否支援文字輸入，
            // 無就 detect 文字訊息完全無回應)。
            hello.put("response_mode", "auto");
            JSONObject features = new JSONObject();
            features.put("mcp", true);
            hello.put("features", features);
            hello.put("transport", "websocket");
            JSONObject audioParams = new JSONObject();
            // 在此宣告以符合協定預期的 hello 形狀，即使第一階段尚未串流音訊——伺服器
            // 只需要它來協商音訊開始流動時的參數，而完全省略它，會有風險：有些伺服器
            // 假設 audio_params 一定存在。
            audioParams.put("format", "opus");
            audioParams.put("sample_rate", 16000);
            audioParams.put("channels", 1);
            audioParams.put("frame_duration", 60);
            hello.put("audio_params", audioParams);
            return hello;
        } catch (JSONException e) {
            throw new IOException("failed to build hello message", e);
        }
    }

    private void readHttpUpgradeResponse(InputStream in, String expectedKey) throws IOException {
        StringBuilder headerText = new StringBuilder();
        int consecutiveNewlines = 0;
        // 逐位元組讀取，直到結束 HTTP 回應標頭的空行（「\r\n\r\n」）——對應
        // WebSocketServer.readByteOrThrow() 中不信任解析中途 -1／EOF 的謹慎做法。
        while (consecutiveNewlines < 4) {
            int b = in.read();
            if (b == -1) throw new IOException("connection closed during HTTP upgrade handshake");
            headerText.append((char) b);
            if (b == '\r' || b == '\n') {
                consecutiveNewlines++;
            } else {
                consecutiveNewlines = 0;
            }
            if (headerText.length() > 16384) {
                throw new IOException("HTTP upgrade response headers too large");
            }
        }
        String response = headerText.toString();
        int eol = response.indexOf("\r\n");
        if (eol < 0) throw new IOException("malformed HTTP upgrade response (no status line)");
        String firstLine = response.substring(0, eol);
        // 狀態碼要是第二個 token（HTTP/1.1 101 ...），contains("101") 會誤收例如 "400 ... 101"
        String[] statusParts = firstLine.trim().split("\\s+");
        if (statusParts.length < 2 || !"101".equals(statusParts[1])) {
            throw new IOException("server rejected WebSocket upgrade: " + firstLine.trim());
        }
        String acceptHeader = extractHeader(response, "sec-websocket-accept");
        String expectedAccept = computeAccept(expectedKey);
        if (acceptHeader == null || !acceptHeader.trim().equals(expectedAccept)) {
            throw new IOException("Sec-WebSocket-Accept mismatch (possible proxy/protocol issue)");
        }
    }

    private static String extractHeader(String rawHeaders, String nameLower) {
        for (String line : rawHeaders.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().toLowerCase(java.util.Locale.US).equals(nameLower)) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }

    // ---------------- 讀取迴圈（背景執行緒）----------------

    private void readLoop(InputStream in, Object helloLock, boolean[] helloReceived, String[] helloError) {
        // 獨立記下「這次跳出 loop 是不是因為收到 server 的 close frame
        // (0x8)」, 用獨立旗標分辨 server 主動 close 與用戶 disconnect。
        final boolean[] serverClosed = {false};
        try {
            // 分片重組：首片 (text/binary, fin=0) + 若干 continuation (0x0)，fin=1 先當一個完整訊息。
            // 控制 frame (close/ping/pong) 不會分片，可以夾在分片中間，照常即時處理。
            final java.io.ByteArrayOutputStream fragBuf = new java.io.ByteArrayOutputStream();
            int fragOpcode = -1;
            readLoopBody: while (open) {
                Frame frame = readFrame(in);
                if (frame == null) break; // EOF/closed

                int opcode = frame.opcode;
                byte[] data = frame.payload;
                if (opcode == 0x0 || ((opcode == 0x1 || opcode == 0x2) && !frame.fin)) {
                    if (opcode != 0x0) {
                        fragOpcode = opcode;
                        fragBuf.reset();
                    } else if (fragOpcode == -1) {
                        continue; // 沒有首片的孤立 continuation，丟棄
                    }
                    fragBuf.write(data, 0, data.length);
                    if (fragBuf.size() > 8 * 1024 * 1024) {
                        throw new IOException("fragmented message too large");
                    }
                    if (!frame.fin) continue;
                    opcode = fragOpcode;
                    data = fragBuf.toByteArray();
                    fragOpcode = -1;
                    fragBuf.reset();
                }

                switch (opcode) {
                    case 0x1: // 文字
                        try {
                            handleTextMessage(new String(data, StandardCharsets.UTF_8),
                                    helloLock, helloReceived);
                        } catch (RuntimeException e) {
                            // 單一訊息處理出錯不應該拆斷整條連線（否則觸發重連、丟失後續訊息）
                            Log.w(TAG, "text message handler failed, skipping: " + e);
                        }
                        break;
                    case 0x2: { // 二進位（Opus 音訊）
                        // 第二階段：將原始 Opus payload 交給 MainActivity 所接上的任何 AudioSink
                        // （見 setAudioSink()）——XiaozhiClient 本身沒有音訊／編解碼知識，如同
                        // MCP 工具呼叫是委派給 McpBridge 而非就地處理。
                        AudioSink sink = audioSink;
                        if (sink != null) {
                            try {
                                sink.onIncomingOpusFrame(data);
                            } catch (RuntimeException e) {
                                Log.w(TAG, "audio sink failed, skipping frame: " + e);
                            }
                        }
                        break;
                    }
                    case 0x8: // 關閉
                        // close frame payload 通常帶 2-byte close code (可選再加
                        // UTF-8 reason, 見 RFC 6455 §5.5.1) - 盡量解讀出來幫診斷。
                        Log.w(TAG, "Server sent WebSocket close frame" + describeCloseFrame(data));
                        // 收到 close 要回一個 close 完成雙向 handshake (RFC 6455),
                        // 再用 labeled break 立刻跳出 read loop (不是只跳 switch),
                        // 等 finally 可以立刻執行 (觸發重連)。
                        //
                        // 用獨立 serverClosed 旗標記「server 主動 close」，
                        // 不靠 open 共用旗標 (與用戶 disconnect 分辨)。
                        serverClosed[0] = true;
                        try {
                            sendFrame(out, (byte) 0x8, new byte[0]);
                        } catch (IOException ignored) {
                            // 對方可能已經全關了這個 socket - 送不到也沒關係, 反正
                            // 已經跳出去做 cleanup 了。
                        }
                        open = false;
                        break readLoopBody;
                    case 0x9: // ping -> pong
                        try {
                            sendFrame(out, (byte) 0xA, data);
                        } catch (IOException e) {
                            open = false;
                        }
                        break;
                    default:
                        break;
                }
            }
        } catch (IOException e) {
            if (open) {
                Log.i(TAG, "Read loop ended: " + e.getMessage());
            }
        } finally {
            // "open 還未被改過 (真正意外, 例如 IOException) 或者 serverClosed"
            // 兩種都算意外斷線，觸發重連。用戶自己 disconnect() 不經這條路。
            boolean wasUnexpected = open || serverClosed[0];
            open = false;
            closeQuietly();
            synchronized (helloLock) {
                if (!helloReceived[0]) {
                    helloError[0] = "connection closed before server hello";
                    helloLock.notifyAll();
                }
            }
            if (wasUnexpected) {
                // 只在「非預期」斷線時觸發——disconnect() 已自行發布它自己的
                // 「disconnected」狀態並呼叫 closeQuietly()，因此這樣可避免使用者主動關
                // 閉時出現重複／誤導的事件。
                EventBus.get().publish(EVT_STATE, "{\"state\":\"disconnected\",\"reason\":\"connection lost\"}");
                DisconnectListener listener = disconnectListener;
                if (listener != null) {
                    listener.onUnexpectedDisconnect();
                }
            }
        }
    }

    /** 盡力解碼 WebSocket 關閉幀的 payload，供記錄日誌使用（RFC 6455 §5.5.1：
     * 選用的 2 位元組大端序關閉碼，後面可選擇性接 UTF-8 原因字串）。若
     * payload 不存在／格式錯誤則回傳空字串——它純粹是為了讓「伺服器為何對我們
     * 關閉」能由 logcat 診斷，而不是用來驅動任何行為決策，因此刻意絕不拋出例
     * 外。 */
    private static String describeCloseFrame(byte[] payload) {
        if (payload == null || payload.length < 2) return "";
        int code = ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
        String reason = "";
        if (payload.length > 2) {
            try {
                reason = new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                // 原因中的 UTF-8 格式錯誤——仍回報關閉碼，只是不附原因字串。
            }
        }
        return " (code=" + code + (reason.isEmpty() ? "" : ", reason=\"" + reason + "\"") + ")";
    }

    private void handleTextMessage(String json, Object helloLock, boolean[] helloReceived) {
        JSONObject msg;
        try {
            msg = new JSONObject(json);
        } catch (JSONException e) {
            Log.w(TAG, "Malformed JSON from server, ignoring: " + e.getMessage());
            return;
        }
        String type = msg.optString("type", null);
        if (type == null) {
            Log.w(TAG, "Message missing 'type', ignoring: " + json);
            return;
        }

        if (!helloReceived[0] && "hello".equals(type) && "websocket".equals(msg.optString("transport"))) {
            sessionId = msg.optString("session_id", null);
            synchronized (helloLock) {
                helloReceived[0] = true;
                helloLock.notifyAll();
            }
            return;
        }

        switch (type) {
            case "stt":
                // 區分 server 完全沒收到 audio / 收到但辨識不到 / 辨識到但 llm/tts 無跟上。
                Log.i(TAG, "STT result: " + msg.optString("text"));
                EventBus.get().publish(EVT_STT, "{\"text\":\"" + jsonEscape(msg.optString("text")) + "\"}");
                break;
            case "llm":
                Log.i(TAG, "LLM response: emotion=" + msg.optString("emotion") + " text=" + msg.optString("text"));
                EventBus.get().publish(EVT_LLM, "{\"emotion\":\"" + jsonEscape(msg.optString("emotion"))
                        + "\",\"text\":\"" + jsonEscape(msg.optString("text")) + "\"}");
                break;
            case "tts": {
                String ttsState = msg.optString("state");
                Log.i(TAG, "TTS state: " + ttsState + " text=" + msg.optString("text"));
                EventBus.get().publish(EVT_TTS, "{\"state\":\"" + jsonEscape(ttsState)
                        + "\",\"text\":\"" + jsonEscape(msg.optString("text")) + "\"}");
                TtsStateListener listener = ttsStateListener;
                if (listener != null) {
                    listener.onTtsState(ttsState);
                }
                break;
            }
            case "mcp":
                handleMcpMessage(msg.optJSONObject("payload"));
                break;
            case "system":
                EventBus.get().publish(EVT_SYSTEM, "{\"command\":\"" + jsonEscape(msg.optString("command")) + "\"}");
                break;
            case "alert":
                EventBus.get().publish(EVT_ALERT, "{\"status\":\"" + jsonEscape(msg.optString("status"))
                        + "\",\"message\":\"" + jsonEscape(msg.optString("message"))
                        + "\",\"emotion\":\"" + jsonEscape(msg.optString("emotion")) + "\"}");
                break;
            case "custom":
                EventBus.get().publish(EVT_CUSTOM, String.valueOf(msg.opt("payload")));
                break;
            default:
                Log.i(TAG, "Unhandled message type '" + type + "': " + json);
                break;
        }
    }

    // ---------------- MCP（工具探索／呼叫）----------------

    /** 伺服器->裝置的 MCP payload 為 JSON-RPC 2.0。對這台機器人而言，只有
     * 「initialize」、「tools/list」與「tools/call」有意義（見
     * mcp-protocol.md）；其他任何方法都會得到一般的 JSON-RPC「method not
     * found」錯誤回覆，使伺服器自己的請求／回應記帳不會為了永遠不會回答的 id
     * 而卡住。 */
    private void handleMcpMessage(JSONObject payload) {
        if (payload == null) return;
        EventBus.get().publish(EVT_MCP, "{\"direction\":\"in\",\"payload\":" + payload.toString() + "}");
        // 不同於 EventBus 自己的 publish() 日誌（限制為約每 2 秒一次，用於「有沒
        // 有人在聽」的診斷，而非 payload 內容），這裡以完整細節記錄每一則傳入的
        // MCP 訊息——MCP 流量很低（每個工作階段只有少數幾則訊息，並非洪流），因此
        // 不會有灌爆 logcat 的風險，而每一行都有實際的 method／id／params，正是
        // 診斷伺服器重試／重複請求模式所需要的。
        Log.i(TAG, "MCP in: " + payload.toString());

        String method = payload.optString("method", null);
        if (method == null) {
            // 對我們所送出的裝置->伺服器請求的回應——第一階段從不送出任何由裝置發起的
            // MCP 請求，因此目前沒有東西可與之對應。透過上方的 EVT_MCP 發布來記錄。
            return;
        }
        // Device-initiated notifications (e.g. "notifications/initialized") are
        // 單向（依 JSON-RPC）：沒有 id，不預期回覆。對照 mcp_server.cc
        // ParseMessage 開頭 `if (method_str.find("notifications") == 0) return;`。
        // 之前這裡跌落 default 回了個沒有 id 的 error 包，屬 malformed response，
        // server 很容易因此掟線 (close frame)，所以直接靜默吞了它。
        if (method.startsWith("notifications")) {
            return;
        }
        Object idRaw = payload.opt("id");

        try {
            JSONObject result;
            switch (method) {
                case "initialize": {
                    // 官方 vision 鏈路 (mcp_server.cc ParseCapabilities +
                    // esp32_camera.cc Explain): 後端經 params.capabilities.vision
                    // 話給 device 知相片 POST 去邊 (http URL + token)。
                    // 不記下就會行了 inline 舊路，server 看不到相、亂答。
                    try {
                        JSONObject params = payload.optJSONObject("params");
                        JSONObject caps = params != null
                                ? params.optJSONObject("capabilities") : null;
                        JSONObject vision = caps != null
                                ? caps.optJSONObject("vision") : null;
                        if (vision != null) {
                            String url = vision.optString("url", "");
                            String token = vision.optString("token", "");
                            if (!url.isEmpty()) {
                                visionUrl = url;
                                visionToken = token;
                                Log.i(TAG, "vision config: url=" + url
                                        + " tokenLen=" + token.length());
                            } else {
                                Log.i(TAG, "initialize without vision capability");
                            }
                        } else {
                            Log.i(TAG, "initialize without vision capability");
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "failed parsing vision capability", e);
                    }
                    result = new JSONObject();
                    JSONObject serverInfo = new JSONObject();
                    serverInfo.put("name", "open-alpha2");
                    serverInfo.put("version", "1.0");
                    result.put("protocolVersion", "2024-11-05");
                    result.put("serverInfo", serverInfo);
                    // 必須是 {"tools": {}}（帶有「tools」鍵的物件），而不是空物件——與
                    // mcp-protocol.md 自己的 initialize 回應範例所示的形狀一致。空的
                    // capabilities 物件可能被解讀為「這台裝置完全不支援工具」，這很可能就是
                    // 伺服器持續重試 tools/list 的原因：它在等待一個從未收到的、宣告了能力的
                    // 回應。
                    JSONObject capabilities = new JSONObject();
                    capabilities.put("tools", new JSONObject());
                    result.put("capabilities", capabilities);
                    sendMcpResult(idRaw, result);
                    break;
                }
                case "tools/list": {
                    McpBridge bridge = mcpBridge;
                    if (bridge == null) {
                        sendMcpError(idRaw, -32000, "robot backend not ready");
                        break;
                    }
                    result = bridge.listTools();
                    sendMcpResult(idRaw, result);
                    break;
                }
                case "tools/call": {
                    McpBridge bridge = mcpBridge;
                    if (bridge == null) {
                        sendMcpError(idRaw, -32000, "robot backend not ready");
                        break;
                    }
                    JSONObject params = payload.optJSONObject("params");
                    String toolName = params != null ? params.optString("name", "") : "";
                    JSONObject arguments = params != null ? params.optJSONObject("arguments") : null;
                    if (arguments == null) arguments = new JSONObject();
                    // 耗時 tool (如 take_photo + vision round trip 可阻塞 1-2s)
                    // 不可以直接在 readLoop thread 同步做，否則阻塞期間回不到
                    // ping/收不到其他 message，底層 socket 會被判死
                    // ("SSLProtocolException: bad write retry")。搬去獨立
                    // background thread，readLoop 繼續讀下一個 frame。
                    // sendMcpResult()/sendMcpError() 經 synchronized sendFrame()，
                    // 跨 thread 本身 thread-safe。
                    final Object toolCallId = idRaw;
                    final String finalToolName = toolName;
                    final JSONObject finalArguments = arguments;
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                JSONObject toolResult = bridge.callTool(finalToolName, finalArguments);
                                sendMcpResult(toolCallId, toolResult);
                            } catch (Exception e) {
                                Log.e(TAG, "MCP tools/call '" + finalToolName
                                        + "' failed on background thread", e);
                                try {
                                    sendMcpError(toolCallId, -32603, "internal error: " + e.getMessage());
                                } catch (Exception inner) {
                                    Log.e(TAG, "Failed to send MCP error reply "
                                            + "for '" + finalToolName + "'", inner);
                                }
                            }
                        }
                    }, "XiaozhiMcpToolCall").start();
                    break;
                }
                default:
                    sendMcpError(idRaw, -32601, "method not found: " + method);
                    break;
            }
        } catch (Exception e) {
            // 建構／執行回應時的任何非預期失敗，仍會得到 JSON-RPC 錯誤回覆，而不是悄
            // 悄丟棄請求——被丟棄的 id 會讓伺服器自己的待處理請求記帳一直懸著。
            Log.e(TAG, "MCP dispatch error for method '" + method + "'", e);
            try {
                sendMcpError(idRaw, -32603, "internal error: " + e.getMessage());
            } catch (Exception inner) {
                Log.e(TAG, "Failed to send MCP error reply", inner);
            }
        }
    }

    private void sendMcpResult(Object id, JSONObject result) throws JSONException, IOException {
        JSONObject payload = new JSONObject();
        payload.put("jsonrpc", "2.0");
        putIdMatchingType(payload, id);
        payload.put("result", result);
        sendMcpEnvelope(payload);
    }

    private void sendMcpError(Object id, int code, String message) throws JSONException, IOException {
        JSONObject payload = new JSONObject();
        payload.put("jsonrpc", "2.0");
        putIdMatchingType(payload, id);
        JSONObject error = new JSONObject();
        error.put("code", code);
        error.put("message", message);
        payload.put("error", error);
        sendMcpEnvelope(payload);
    }

    /** JSON-RPC 的 id 通常是數字，但規格也允許字串 id——伺服器送來什麼型別就原
     * 樣轉送，而不要假設是 int，因為 org.json 的 put() 多載不可互換（以
     * String 來回傳遞的 int id 會破壞某些伺服器實作中嚴格型別的對應）。 */
    private static void putIdMatchingType(JSONObject payload, Object id) throws JSONException {
        if (id instanceof Integer || id instanceof Long) {
            payload.put("id", ((Number) id).longValue());
        } else if (id != null) {
            payload.put("id", id.toString());
        }
        // id == null（JSON-RPC 通知，不預期回覆）——省略該欄位。
    }

    private void sendMcpEnvelope(JSONObject payload) throws JSONException, IOException {
        JSONObject envelope = new JSONObject();
        if (sessionId != null) envelope.put("session_id", sessionId);
        envelope.put("type", "mcp");
        envelope.put("payload", payload);
        Log.i(TAG, "MCP out: " + payload.toString());
        EventBus.get().publish(EVT_MCP, "{\"direction\":\"out\",\"payload\":" + payload.toString() + "}");
        sendJson(envelope);
    }

    // ---------------- 幀 I/O ----------------

    private static final class Frame {
        final int opcode;
        final byte[] payload;
        final boolean fin;
        Frame(int opcode, byte[] payload, boolean fin) {
            this.opcode = opcode;
            this.payload = payload;
            this.fin = fin;
        }
    }

    /** 讀取一個伺服器->用戶端幀。伺服器幀從不遮罩（遮罩是 RFC 6455 中
     *  僅限用戶端到伺服器的要求），與 WebSocketServer 自己的 readLoop()
     *  對反方向的假設一致。分片（fin=false）由 readLoop()
     *  重組，這裡只負責讀單一 frame 並帶出 fin 位元。 */
    private Frame readFrame(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 == -1) return null;
        int b1 = readByteOrThrow(in);

        boolean fin = (b0 & 0x80) != 0;
        int opcode = b0 & 0x0F;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7F;

        if (len == 126) {
            len = (readByteOrThrow(in) << 8) | readByteOrThrow(in);
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) {
                len = (len << 8) | readByteOrThrow(in);
            }
        }

        final long MAX_FRAME_PAYLOAD_BYTES = 8L * 1024 * 1024; // 相較於 WebSocketServer 的
        // 1MB 上限寬鬆——單一帶有 Opus 的 TTS 文字幀很小，但此上限也在音訊路徑存
        // 在之前保護第一階段免受格式錯誤／惡意回應的影響，因此維持保守，而非無上
        // 限。
        if (len < 0 || len > MAX_FRAME_PAYLOAD_BYTES) {
            throw new IOException("frame payload too large: " + len);
        }

        byte[] mask = null;
        if (masked) {
            mask = new byte[4];
            int read = 0;
            while (read < 4) {
                int n = in.read(mask, read, 4 - read);
                if (n < 0) throw new IOException("EOF while reading frame mask");
                read += n;
            }
        }

        byte[] payload = new byte[(int) len];
        int read = 0;
        while (read < len) {
            int n = in.read(payload, read, (int) len - read);
            if (n < 0) throw new IOException("EOF while reading frame payload");
            read += n;
        }
        if (masked) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= mask[i % 4];
            }
        }
        return new Frame(opcode, payload, fin);
    }

    private static int readByteOrThrow(InputStream in) throws IOException {
        int b = in.read();
        if (b == -1) throw new IOException("Unexpected EOF while reading WebSocket frame header");
        return b;
    }

    /** 傳送一個用戶端->伺服器幀。不同於 WebSocketServer.sendFrame()（伺服器->
     * 用戶端，從不遮罩），RFC 6455 要求每個用戶端->伺服器幀都以全新的隨機 32
     * 位元金鑰遮罩。 */
    private static final SecureRandom RANDOM = new SecureRandom();

    /** 只保護 frame 寫入（唔可以用 this：connect() 持 this 等 hello 最多 10 秒，讀取線程回 pong／close
     *  要同一把鎖就會被擋住，hello 前收到 ping／close 時連線失敗要等滿 10 秒先報，而且報錯原因係 timeout）。 */
    private final Object writeLock = new Object();

    private void sendFrame(OutputStream o, byte opcodeByte, byte[] payload) throws IOException {
        synchronized (writeLock) {
            sendFrameLocked(o, opcodeByte, payload);
        }
    }

    private void sendFrameLocked(OutputStream o, byte opcodeByte, byte[] payload) throws IOException {
        if (o == null) throw new IOException("not connected");
        byte firstByte = (byte) (0x80 | opcodeByte); // FIN＋opcode
        int len = payload.length;
        o.write(firstByte);
        byte[] mask = new byte[4];
        RANDOM.nextBytes(mask);
        if (len < 126) {
            o.write(0x80 | len); // 設定 MASK 位元＋長度
        } else if (len <= 0xFFFF) {
            o.write(0x80 | 126);
            o.write((len >> 8) & 0xFF);
            o.write(len & 0xFF);
        } else {
            o.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) {
                o.write((int) ((((long) len) >> (8 * i)) & 0xFF));
            }
        }
        o.write(mask);
        byte[] maskedPayload = new byte[len];
        for (int i = 0; i < len; i++) {
            maskedPayload[i] = (byte) (payload[i] ^ mask[i % 4]);
        }
        o.write(maskedPayload);
        o.flush();
    }

    private void sendCloseFrame() throws IOException {
        OutputStream o = out;
        if (o != null) {
            sendFrame(o, (byte) 0x8, new byte[0]);
        }
    }

    private void closeQuietly() {
        open = false;
        try {
            Socket s = socket;
            if (s != null) s.close();
        } catch (IOException ignored) {
        }
        socket = null;
        out = null;
    }

    // ---------------- 握手金鑰推導 ----------------

    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private static String generateWebSocketKey() {
        byte[] nonce = new byte[16];
        RANDOM.nextBytes(nonce);
        return android.util.Base64.encodeToString(nonce, android.util.Base64.NO_WRAP);
    }

    private static String computeAccept(String clientKey) throws IOException {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] hash = sha1.digest((clientKey + GUID).getBytes(StandardCharsets.UTF_8));
            return android.util.Base64.encodeToString(hash, android.util.Base64.NO_WRAP);
        } catch (Exception e) {
            throw new IOException("SHA-1 unavailable", e);
        }
    }

    // ---------------- URL 解析 ----------------

    /** 極簡的 ws:// ／ wss:// URL 解析器——java.net.URI 對這些協定做元件擷取沒
     * 有問題，但不知道它們的預設連接埠，因此那部分是手動補上的。 */
    private static final class ParsedUrl {
        final String host;
        final int port;
        final boolean secure;
        final String pathAndQuery;

        private ParsedUrl(String host, int port, boolean secure, String pathAndQuery) {
            this.host = host;
            this.port = port;
            this.secure = secure;
            this.pathAndQuery = pathAndQuery;
        }

        static ParsedUrl parse(String wsUrl) throws IOException {
            try {
                URI uri = new URI(wsUrl);
                String scheme = uri.getScheme();
                if (scheme == null) throw new IOException("URL missing scheme (expected ws:// or wss://): " + wsUrl);
                boolean secure;
                if (scheme.equalsIgnoreCase("wss")) {
                    secure = true;
                } else if (scheme.equalsIgnoreCase("ws")) {
                    secure = false;
                } else {
                    throw new IOException("unsupported scheme '" + scheme + "' (expected ws:// or wss://)");
                }
                String host = uri.getHost();
                if (host == null) throw new IOException("URL missing host: " + wsUrl);
                int port = uri.getPort();
                if (port == -1) port = secure ? 443 : 80;
                String path = uri.getRawPath();
                if (path == null || path.isEmpty()) path = "/";
                String query = uri.getRawQuery();
                String pathAndQuery = query != null ? path + "?" + query : path;
                return new ParsedUrl(host, port, secure, pathAndQuery);
            } catch (URISyntaxException e) {
                throw new IOException("malformed WebSocket URL: " + wsUrl, e);
            }
        }
    }

    private static String jsonEscape(String s) {
        return JsonUtil.esc(s);
    }
}


