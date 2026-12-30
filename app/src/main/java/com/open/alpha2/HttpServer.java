package com.open.alpha2;

import android.content.res.AssetManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 直接建立在 java.net.ServerSocket 之上的極簡、無相依的 HTTP/1.1 伺服器
 * ——刻意不使用 NanoHTTPD 或其他函式庫，以符合 SDK 自己「僅限 Android 框
 * 架＋JDK」的相依政策。
 *
 * 職責：
 *
 * - 從 assets/web/ 提供靜態檔案（HTML/JS/CSS 控制面板）。
 *
 * - 將「/api/*」請求分派給可插拔的 {@link ApiHandler}（由擁有
 *    Alpha2RobotApi 實例的 MainActivity 實作）。
 *
 * - 偵測「/ws」上的 WebSocket 升級請求，並將原始 socket 交給 {@link
 *    WebSocketServer} 處理 RFC 6455 握手與幀。
 *
 * - 將「/stream/*」請求分派給可插拔的 {@link StreamHandler}，由它在連線
 *    的整個生命週期內擁有原始 socket（用於 MJPEG 相機畫面，那是單一長壽
 *    命的回應，而非請求／回應配對）。
 *
 * 透過快取執行緒池，每個連線一個執行緒；此面板的流量低、屬互動式，因此在
 * 這裡這比 NIO 更簡單也更穩健。串流連線只會在用戶端保持連線期間佔用一個
 * 池中執行緒——對此面板預期少數幾個瀏覽器分頁的規模而言沒問題，但在網際網
 * 路規模就不行，而那超出了區域網路測試工具的範圍。
 */
public class HttpServer implements Runnable {
    private static final String TAG = "HttpServer";
    public static final int PORT = 8888;
    /** 客戶端讀取逾時：閒置 keep-alive／卡住的連線不再無限佔住 pool thread（WebSocket 升級後由 WebSocketServer 自己覆寫）。 */
    private static final int CLIENT_READ_TIMEOUT_MS = 60_000;
    /** 由收到 request 第一個 byte 起，request line＋全部 header 必須喺呢段時間內讀完（防 slowloris：
     *  SO_TIMEOUT 只係每次 read 計，每 59 秒送 1 byte 就可以永遠佔住 128 個連線 slot 之一）。 */
    static final int HEADER_DEADLINE_MS = 15_000;

    /**
     * Header 階段專用 InputStream：第一個 byte 到達後開始計 HEADER_DEADLINE_MS，每次 read 前把 SO_TIMEOUT
     * 收窄到剩餘時間；超時拋 SocketTimeoutException（handleClient 當閒置逾時靜靜關線）。
     * 不做任何 buffering，所以 WebSocket 升級仍然見到標頭結束後「確切」嘅第一個 byte。
     */
    static final class HeaderDeadlineStream extends InputStream {
        private final InputStream in;
        private final Socket socket;
        private long deadlineAtMs = 0; // 0＝未開始（等第一個 byte，用一般 idle timeout）

        HeaderDeadlineStream(InputStream in, Socket socket) {
            this.in = in;
            this.socket = socket;
        }

        @Override
        public int read() throws IOException {
            if (deadlineAtMs != 0) {
                long left = deadlineAtMs - System.currentTimeMillis();
                if (left <= 0) throw new java.net.SocketTimeoutException("header deadline exceeded");
                socket.setSoTimeout((int) Math.min(left, CLIENT_READ_TIMEOUT_MS));
            }
            int b = in.read();
            if (b != -1 && deadlineAtMs == 0) {
                deadlineAtMs = System.currentTimeMillis() + HEADER_DEADLINE_MS;
            }
            return b;
        }

        /** header 讀完：還原一般 read timeout（body／WebSocket／stream 各自處理）。 */
        void done() throws IOException {
            socket.setSoTimeout(CLIENT_READ_TIMEOUT_MS);
        }
    }

    /**
     * 用於需要原始 POST 本體位元組、而非 UTF-8 解碼後字串的端點——目前只有對
     * 講機音訊上傳，其本體是任意二進位 PCM，而 UTF-8 解碼（如
     * ApiHandler.handle() 的 body 參數所做的）會破壞不是有效 UTF-8 的位元組
     * 序列。回傳要送回的 ApiResponse，與 ApiHandler 相同。
     */
    public interface RawUploadHandler {
        ApiResponse handle(String path, Map<String, String> query, byte[] body,
                Map<String, String> headers);
    }

    /** 由 MainActivity 實作，以 JSON（或純文字）本文回應「/api/...」呼叫。 */
    public interface ApiHandler {
        /** 回傳原始回應本文；contentType 通常應為「application/json」。 */
        ApiResponse handle(String path, Map<String, String> query, String method, String body,
                Map<String, String> headers);
    }

    /**
     * 由 MainActivity 實作，用來處理不適合單一回應 ApiHandler 模型的
     * 「/stream/...」請求——處理器會收到仍開啟的 socket，並擁有對它的寫入（含
     * 標頭），直到用戶端斷線或串流自行結束。對應
     * WebSocketServer.handleUpgrade() 對「/ws」擁有 socket 的方式，只是沒有
     * WebSocket 的幀／握手。
     */
    public interface StreamHandler {
        void handle(String path, Map<String, String> query, java.net.Socket socket,
                Map<String, String> headers) throws IOException;
    }

    /**
     * 「/ws」升級的閘門（HttpServer 本身沒有 Context，因此無法直接查詢
     * PanelAuth——由 MainActivity 提供檢查，與 /api/* 相同的 requireAuth 邏輯；
     * 回傳 null 表示允許，回傳 401 ApiResponse 則在 101 握手之前以純 HTTP 錯
     * 誤拒絕）。瀏覽器的 WebSocket 無法設定自訂標頭，因此此檢查接受查詢參數
     * {@code panel_token} 作為退路（見 PanelAuth）。
     */
    public interface WsAuthGate {
        ApiResponse check(String path, Map<String, String> query, Map<String, String> headers);
    }

    public static final class ApiResponse {
        public final int status;
        public final String contentType;
        public final String body;
        /** 額外的回應標頭（例如 401 時的 WWW-Authenticate）；null = 無。 */
        public final Map<String, String> headers;

        public ApiResponse(int status, String contentType, String body) {
            this(status, contentType, body, null);
        }

        public ApiResponse(int status, String contentType, String body,
                Map<String, String> headers) {
            this.status = status;
            this.contentType = contentType;
            this.body = body;
            this.headers = headers;
        }

        public static ApiResponse ok(String json) {
            return new ApiResponse(200, "application/json; charset=utf-8", json);
        }

        /** {"ok":true} 快捷（之前 30+ 處各自寫全字面，經 JsonUtil.okTrue 單一來源）。 */
        public static ApiResponse okTrue() {
            return ok(JsonUtil.okTrue());
        }

        /** {"ok":<bool>} 快捷（okTrue 的動態版；之前 6 處各自砌字串）。 */
        public static ApiResponse okBool(boolean ok) {
            return ok("{\"ok\":" + ok + "}");
        }

        private static ApiResponse of(int status, String message) {
            return new ApiResponse(status, "application/json; charset=utf-8",
                    JsonUtil.okFalse(String.valueOf(message)));
        }

        public static ApiResponse error(String message) {
            return of(500, message);
        }

        public static ApiResponse badRequest(String message) {
            return of(400, message);
        }

        /** 面板 token 閘口用（見 PanelAuth）：未帶／帶錯 token 即 401，不是 400/500。
         *  附 WWW-Authenticate: Bearer realm="panel"（標準 401 語義，curl／Swagger
         *  才知要帶 Authorization: Bearer）。 */
        /** 認證錯誤太多被節流（見 AuthThrottle）：429＋Retry-After（秒，向上取整）。 */
        public static ApiResponse tooManyRequests(long retryAfterMs) {
            long secs = Math.max(1, (retryAfterMs + 999) / 1000);
            Map<String, String> h = new HashMap<String, String>();
            h.put("Retry-After", String.valueOf(secs));
            return new ApiResponse(429, "application/json; charset=utf-8",
                    JsonUtil.okFalse("too many failed attempts, retry in " + secs + "s"), h);
        }

        public static ApiResponse unauthorized(String message) {
            Map<String, String> h = new HashMap<String, String>();
            h.put("WWW-Authenticate", "Bearer realm=\"panel\"");
            return new ApiResponse(401, "application/json; charset=utf-8",
                    JsonUtil.okFalse(String.valueOf(message)), h);
        }
    }

    private final AssetManager assets;
    private final ApiHandler apiHandler;
    private final StreamHandler streamHandler;
    private final RawUploadHandler rawUploadHandler;
    // 有界 pool：最多 MAX_CONCURRENT_CLIENTS 條連線 thread ＋ 1 條 accept loop。SynchronousQueue＝不排隊，
    // 滿了即 RejectedExecutionException（run() 會關連線）；空閒 thread 60 秒後回收，行為與舊 cached pool 一致。
    private final ExecutorService pool = new java.util.concurrent.ThreadPoolExecutor(
            0, MAX_CONCURRENT_CLIENTS + 1, 60L, TimeUnit.SECONDS,
            new java.util.concurrent.SynchronousQueue<Runnable>());
    /**
     * 同時處理中的連線上限（cached pool 每連線一條 thread，沒有上限會被連線洪水拖死整個 app）。
     * WebSocket／串流等長連線都計入；128 遠高於正常面板（幾個瀏覽器 × 每個最多 6 條）用量。
     * 超出就直接關閉新連線。
     */
    static final int MAX_CONCURRENT_CLIENTS = 128;

    /** 全域「處理中 request body」位元組預算：讀 body 前先預留，request 處理完（或失敗）釋放；超出回 503。 */
    static final long MAX_INFLIGHT_BODY_BYTES = 64L * 1024 * 1024;
    private final java.util.concurrent.atomic.AtomicLong bodyInFlight = new java.util.concurrent.atomic.AtomicLong();
    /** 本 thread 當前 request 預留了多少（handleClient 每個 request 完結後釋放）。 */
    private final ThreadLocal<Long> bodyReserved = new ThreadLocal<Long>();

    /**
     * 按 endpoint 的 body 上限（Content-Length 超過即 413）。數字來自各 handler 實際需要：
     * /api/* 全部 POST 都沒有 request body（參數行 query／少量 JSON）→ 256KB；
     * chest 固件 ≤112KB app 鏡像（保留 1MB，等誤傳全鏡像都取到明確 400）；servo 固件固定 7168B；
     * audio 是 walkie-talkie PCM chunk（幾十 KB）；policy zip 內 onnx ≤4MB＋3 個 ≤2MB 小檔 → 12MB；
     * music 是整首歌（舊上限 32MB，唯一真正大的上載）。
     */
    static int maxBodyFor(String path) {
        if (path.startsWith("/upload/music")) return 32 * 1024 * 1024;
        if (path.startsWith("/upload/policy")) return 12 * 1024 * 1024;
        if (path.startsWith("/upload/chest")) return 1024 * 1024;
        if (path.startsWith("/upload/battery")) return 256 * 1024;
        if (path.startsWith("/upload/audio")) return 256 * 1024;
        if (path.startsWith("/upload/servo-fw")) return 64 * 1024;
        if (path.startsWith("/upload/")) return 64 * 1024;   // 未知 upload 路徑：handler 會回錯，不必收大 body
        return 256 * 1024;                                    // /api/* 與其他
    }

    private void releaseBodyBudget() {
        Long r = bodyReserved.get();
        if (r != null) {
            bodyInFlight.addAndGet(-r);
            bodyReserved.remove();
        }
    }

    /** 伺服器注入的內部 header（小寫 key）：連線的真實來源 IP。客戶端送的同名 header 會被覆蓋。 */
    public static final String HDR_REMOTE_ADDR = "x-remote-addr";

    private static String remoteIp(Socket socket) {
        java.net.InetAddress a = socket.getInetAddress();
        if (a == null) return "";
        String h = a.getHostAddress();
        int z = h.indexOf('%'); // IPv6 區域 id
        return z >= 0 ? h.substring(0, z) : h;
    }
    private final java.util.concurrent.atomic.AtomicInteger activeClients =
            new java.util.concurrent.atomic.AtomicInteger();
    private volatile ServerSocket serverSocket;
    private volatile boolean running = false;
    private volatile IOException bindError;
    private final CountDownLatch bindLatch = new CountDownLatch(1);
    /** /ws 升級前閘口（MainActivity 注入 PanelAuth 檢查；null＝不閘，向後兼容）。 */
    private volatile WsAuthGate wsAuthGate;

    /** 由 MainActivity 在 start() 前注入（見 PanelAuth.requireAuth，與 /api/* 同一邏輯）。 */
    public void setWsAuthGate(WsAuthGate gate) {
        this.wsAuthGate = gate;
    }

    /**
     * TLS 已移除，只剩 plain HTTP。之前瀏覽器對自簽 cert 反覆拒絕，且 walkie-talkie
     * mic 在 UI 已永久關閉，TLS 不再需要。這現在是唯一的建構子——僅支援純 HTTP。
     */
    public HttpServer(AssetManager assets, ApiHandler apiHandler, StreamHandler streamHandler,
            RawUploadHandler rawUploadHandler) {
        this.assets = assets;
        this.apiHandler = apiHandler;
        this.streamHandler = streamHandler;
        this.rawUploadHandler = rawUploadHandler;
    }

    /**
     * 阻塞直到監聽 socket 確實已綁定（或綁定失敗）才返回，而不是只把 accept
     * 迴圈提交給執行緒池就立即返回。MainActivity 的裝置端 WebView 在此返回後
     * 會立刻對 127.0.0.1 呼叫 loadUrl()——沒有這段等待，該次首次頁面載入可能
     * 與在池中執行緒上執行的 ServerSocket 建構子競爭，而以連線被拒失敗，在較
     * 慢的首次開機尤其如此。
     */
    public void start() {
        running = true;
        pool.execute(this);
        try {
            bindLatch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (bindError != null) {
            Log.e(TAG, "Server failed to bind port " + PORT, bindError);
        }
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (IOException ignored) {
        }
        pool.shutdownNow();
    }

    @Override
    public void run() {
        try {
            serverSocket = new ServerSocket(PORT);
            Log.i(TAG, "Listening on port " + PORT + " (plain HTTP)");
            bindLatch.countDown();
            while (running) {
                final Socket client;
                try {
                    client = serverSocket.accept();
                } catch (IOException acceptErr) {
                    // 單次 accept 失敗（EMFILE／ECONNABORTED 等）唔可以令整個 server 死：只有 stop() 先退出。
                    if (!running || serverSocket.isClosed()) break;
                    Log.w(TAG, "accept failed, retrying: " + acceptErr);
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    continue;
                }
                final String remoteAddr = String.valueOf(client.getRemoteSocketAddress());
                if (activeClients.incrementAndGet() > MAX_CONCURRENT_CLIENTS) {
                    activeClients.decrementAndGet();
                    Log.w(TAG, "too many connections (>" + MAX_CONCURRENT_CLIENTS + "), rejecting " + remoteAddr);
                    try {
                        client.close();
                    } catch (IOException ignored) {
                    }
                    continue;
                }
                try {
                    pool.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                handleClient(client, remoteAddr);
                            } finally {
                                activeClients.decrementAndGet();
                            }
                        }
                    });
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    // 計數與 pool 之間的短暫競態（舊 thread 還未回池）：當連線過多處理。
                    activeClients.decrementAndGet();
                    Log.w(TAG, "worker pool saturated, rejecting " + remoteAddr);
                    try { client.close(); } catch (IOException ignored) { }
                }
            }
        } catch (IOException e) {
            if (running) {
                Log.e(TAG, "Server socket error", e);
            }
            bindError = e;
            bindLatch.countDown(); // 即使失敗也要解除 start() 的阻塞——不要讓呼叫端卡住
        }
    }
    private void handleClient(Socket socket, String remoteAddr) {
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(CLIENT_READ_TIMEOUT_MS);
            // Keep-alive 迴圈：在同一條 TCP 連線上盡可能服務用戶端送來的所有請求，而
            // 不是處理一個後就關閉。當用戶端送出「Connection: close」、斷線，或請求
            // 無法解析時，迴圈結束。
            boolean keepAlive = true;
            while (keepAlive) {
                try {
                    keepAlive = handleOneRequest(socket);
                } finally {
                    releaseBodyBudget();
                }
            }
        } catch (java.net.SocketTimeoutException e) {
            // 閒置 keep-alive 逾時屬正常關閉，不必 log error stack。
        } catch (RequestLineTooLongException e) {
            Log.w(TAG, "request line > " + MAX_REQUEST_LINE_CHARS + " chars, closing (remote=" + remoteAddr + ")");
        } catch (Exception e) {
            // 例外在此被完整捕捉，且下方的 finally 區塊無論如何都會關閉 socket，因此
            // 不會洩漏執行緒或 socket。remoteAddr 由呼叫端在 accept() 之後立即擷取
            // （見 run()）。
            Log.e(TAG, "handleClient error (remote=" + remoteAddr + ")", e);
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** 在一個已開啟的 socket 上恰好服務一個 HTTP 請求。若連線應保持開啟以供下
     * 一個請求使用（keep-alive）則回傳 true，若應關閉則回傳 false——原因可能
     * 是用戶端要求如此（Connection: close，或沒有 keep-alive 標頭的 HTTP/1.0
     * 請求）、WebSocket 升級／串流／上傳的回應已自行接管或關閉 socket，或用
     * 戶端已斷線（readHttpLine 回傳 null：全新請求行完全沒有任何位元組，即請
     * 求之間的乾淨 EOF）。 */
    private boolean handleOneRequest(Socket socket) throws IOException {
        // 刻意「不」包在 BufferedReader 中：BufferedReader.readLine() 會積極填充
        // 自己的內部緩衝區，可能悄悄吞掉標頭區塊之後的位元組（例如用戶端在升級握
        // 手之後立刻送出的第一個 WebSocket 幀）。由於 WebSocketServer 需要標頭結
        // 束處「確切」的串流位置，因此改為直接從原始 socket 串流一次讀一個位元組
        // 來讀取標頭。
        InputStream rawIn = socket.getInputStream();
        HeaderDeadlineStream hin = new HeaderDeadlineStream(rawIn, socket);
        // keep-alive 迴圈入面上一個 request 可能收窄過 timeout：先還原，等第一個 byte 用一般 idle timeout。
        hin.done();

        String requestLine = readHttpLine(hin);
        if (requestLine == null || requestLine.isEmpty()) {
            return false; // 請求之間的乾淨 EOF，或空行——關閉。
        }
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) {
            return false;
        }
        String method = parts[0];
        String fullPath = parts[1];
        // HTTP/1.0 冇 "Connection: keep-alive" 即係要關線（以前只認 Connection: close，1.0 client 會等到 60 秒 timeout）。
        boolean http10 = parts.length >= 3 && "HTTP/1.0".equalsIgnoreCase(parts[2].trim());

        Map<String, String> headers = new HashMap<>();
        String line;
        // header 上限 100 行。
        int headerLines = 0;
        while ((line = readHttpLine(hin, 8192)) != null && !line.isEmpty()) {
            if (++headerLines > 100) return false;
            int idx = line.indexOf(':');
            if (idx > 0) {
                headers.put(line.substring(0, idx).trim().toLowerCase(java.util.Locale.ROOT),
                        line.substring(idx + 1).trim());
            }
        }

        hin.done(); // header 完整讀完，還原一般 read timeout

        // 認證節流（AuthThrottle）用：來源 IP 一律以 socket 為準，覆寫客戶端自己帶來的同名 header（防偽造）。
        headers.put(HDR_REMOTE_ADDR, remoteIp(socket));

        // 用戶端可以明確要求在這次回應後關閉這條連線（仍是完全有效的 HTTP/1.1）；
        // 遵從該要求，而不是一律繼續迴圈。
        String connectionHeader = headers.get("connection");
        boolean clientWantsClose = (connectionHeader != null && connectionHeader.equalsIgnoreCase("close"))
                || (http10 && !"keep-alive".equalsIgnoreCase(connectionHeader == null ? "" : connectionHeader.trim()));

        String path = fullPath;
        String queryString = "";
        int qIdx = fullPath.indexOf('?');
        if (qIdx >= 0) {
            path = fullPath.substring(0, qIdx);
            queryString = fullPath.substring(qIdx + 1);
        }
        Map<String, String> query = parseQuery(queryString);

        // WebSocket 升級會轉入完全獨立的幀式協定。rawIn 保證恰好位於終止標頭的空
        // 行之後的第一個位元組，因為上方沒有任何地方動用過 BufferedReader。
        String upgrade = headers.get("upgrade");
        if (upgrade != null && upgrade.equalsIgnoreCase("websocket")) {
            if (wsAuthGate != null) {
                ApiResponse gate;
                try {
                    gate = wsAuthGate.check(path, query, headers);
                } catch (Exception e) {
                    Log.e(TAG, "WS auth gate threw", e);
                    gate = ApiResponse.error(String.valueOf(e.getMessage()));
                }
                if (gate != null) {
                    Log.i(TAG, "WS rejected [" + gate.status + "]: " + path);
                    OutputStream wsOut = socket.getOutputStream();
                    writeResponse(wsOut, gate, false);
                    return false;
                }
            }
            WebSocketServer.handleUpgrade(socket, rawIn, headers);
            return false; // 從此處起，socket 生命週期由 WebSocketServer 接管。
        }

        // 串流回應（MJPEG 相機畫面）從此處起接管 socket，與上方的 WebSocket 升級
        // 相同——對於長度未知／無限的畫面，不可能有 Content-Length 回應，因此它完
        // 全無法走一般的 ApiResponse／writeResponse 路徑。
        if (path.startsWith("/stream/") && streamHandler != null) {
            Log.i(TAG, "Stream request: " + method + " " + path);
            try {
                streamHandler.handle(path.substring(8), query, socket, headers);
            } catch (IOException e) {
                // 預期中的例行雜訊，並非缺陷：每當瀏覽器分頁在 MJPEG／麥克風串流仍在寫入
                // 時跳走、重新整理或被關閉，就會觸發（通常表現為「Broken pipe」／EPIPE）
                // ——已由 logcat_2026-07-27 確認，串流處理器自己的 finally 區塊（見
                // handleCameraStream()／handleMicStream()）在這種情況觸發時，已會正確取
                // 消訂閱並釋放相機／麥克風，因此這裡沒有任何需要清理的東西。以 debug 而
                // 非 info 等級記錄，以免讀起來像值得追查的警告。
                Log.d(TAG, "Stream connection closed: " + e.getMessage());
            }
            return false; // 從此處起，socket 生命週期由 streamHandler 接管。
        }

        // /upload/* 可達 32MB：token 要喺讀 body 之前驗，否則匿名連線只宣告 Content-Length 就佔滿 body budget。
        // OPTIONS preflight 唔帶 Authorization，豁免。
        if (path.startsWith("/upload/") && !"OPTIONS".equalsIgnoreCase(method) && wsAuthGate != null) {
            ApiResponse g;
            try {
                g = wsAuthGate.check(path, query, headers);
            } catch (Exception e) {
                Log.e(TAG, "upload auth gate threw", e);
                g = ApiResponse.error(String.valueOf(e.getMessage()));
            }
            if (g != null) {
                writeResponse(socket.getOutputStream(), g, false);
                return false;
            }
        }

        // 唔支援 chunked request body：以前當成冇 body，chunk 資料殘留喺 stream 被當成下一個 request。
        String te = headers.get("transfer-encoding");
        if (te != null && !te.trim().equalsIgnoreCase("identity")) {
            writeResponse(socket.getOutputStream(), new ApiResponse(501, "application/json; charset=utf-8",
                    JsonUtil.okFalse("Transfer-Encoding not supported; send Content-Length")), false);
            return false;
        }

        byte[] rawBody = readBody(socket, rawIn, headers, path);
        if (rawBody == null) return false;

        OutputStream out = socket.getOutputStream();

        // CORS preflight：Bearer header 令跨域 /api 變 non-simple request，瀏覽器會先送
        // OPTIONS 探路——之前無 header 所以不必理，現在要回 200＋Allow-Headers，
        // 否則第三方跨域 panel 加了 Authorization 即全炒（與機面板是與域，無影響）。
        if ("OPTIONS".equalsIgnoreCase(method)) {
            Map<String, String> h = new HashMap<String, String>();
            h.put("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
            h.put("Access-Control-Allow-Headers", "Authorization, Content-Type");
            h.put("Access-Control-Max-Age", "86400");
            writeResponse(out, new ApiResponse(200, "text/plain; charset=utf-8", "", h),
                    !clientWantsClose);
            return !clientWantsClose;
        }

        // /api、/upload 只收 GET／POST（OPTIONS 上面已處理）：PUT／DELETE／PATCH／HEAD 等不是這套 API 的語義，
        // 之前會被當 GET 照行。注意：API 設計本身是 GET 帶 query 做動作（spec 216 GET／22 POST），
        // 所以這裡不做「mutation 必須 POST」，只是收窄到實際用到的兩個 method。
        if ((path.startsWith("/api/") || path.startsWith("/upload/"))
                && !"GET".equalsIgnoreCase(method) && !"POST".equalsIgnoreCase(method)) {
            Map<String, String> h = new HashMap<String, String>();
            h.put("Allow", "GET, POST, OPTIONS");
            writeResponse(out, new ApiResponse(405, "application/json; charset=utf-8",
                    JsonUtil.okFalse("method not allowed: " + method), h), !clientWantsClose);
            return !clientWantsClose;
        }

        if (path.startsWith("/upload/") && rawUploadHandler != null) {
            Log.i(TAG, "Upload request: " + method + " " + path + " (" + rawBody.length + " bytes)");
            ApiResponse resp;
            try {
                resp = rawUploadHandler.handle(path.substring(8), query, rawBody, headers);
            } catch (Exception e) {
                Log.e(TAG, "Upload handler threw", e);
                resp = ApiResponse.error("Upload handler error: " + e.getMessage());
            }
            writeResponse(out, resp, !clientWantsClose);
            return !clientWantsClose;
        }

        String body = new String(rawBody, StandardCharsets.UTF_8);

        if (path.startsWith("/api/")) {
            // response body 只 log 頭 200 字（ssid/uuid/vision token 不入 logcat）。
            Log.i(TAG, "API request: " + method + " " + path + (queryString.isEmpty() ? "" : "?" + redactQuery(queryString)));
            ApiResponse resp;
            try {
                resp = apiHandler.handle(path.substring(5), query, method, body, headers);
                String bodyLog = resp.body != null && resp.body.length() > 200
                        ? resp.body.substring(0, 200) + "…(" + resp.body.length() + "B)" : resp.body;
                Log.i(TAG, "API response [" + resp.status + "]: " + path + " -> " + bodyLog);
            } catch (IllegalArgumentException e) {
                // 1+2 OpenAPI 校驗失敗 → 400 而非 500 (對應 ApiValidator 拋出的參數錯誤)
                Log.w(TAG, "API bad request for " + path + ": " + e.getMessage());
                resp = ApiResponse.badRequest(String.valueOf(e.getMessage()));
            } catch (Exception e) {
                Log.e(TAG, "API handler error for " + path, e);
                resp = ApiResponse.error(String.valueOf(e.getMessage()));
            }
            writeResponse(out, resp, !clientWantsClose);
        } else {
            boolean isHead = "HEAD".equalsIgnoreCase(method);
            if (!isHead && !"GET".equalsIgnoreCase(method)) {
                Map<String, String> h = new HashMap<String, String>();
                h.put("Allow", "GET, HEAD, OPTIONS");
                writeResponse(out, new ApiResponse(405, "application/json; charset=utf-8",
                        JsonUtil.okFalse("method not allowed: " + method), h), !clientWantsClose);
                return !clientWantsClose;
            }
            serveStatic(out, path, !clientWantsClose, isHead);
        }
        return !clientWantsClose;
    }

    private void serveStatic(OutputStream out, String path, boolean keepAlive, boolean headOnly) throws IOException {
        if (path.equals("/") || path.isEmpty()) {
            path = "/index.html";
        }
        // 擋 ..（AssetManager 是否會 normalize 未驗證，不冒險）。
        if (path.contains("..")) {
            byte[] msg = "Not found".getBytes(StandardCharsets.UTF_8);
            writeResponse(out, 404, "text/plain; charset=utf-8", msg, keepAlive, true, headOnly);
            return;
        }
        // 1+2：處理 /docs 與 /.well-known 別名的目錄索引（aapt 會移除以點開頭的檔案，因此退而使用不含點的 well-known）
        if (path.equals("/docs") || path.equals("/docs/")) {
            path = "/docs/index.html";
        }
        if (path.startsWith("/.well-known/")) {
            // aapt 唔打包點開頭嘅 folder，所以檔案放喺 web/well-known/。
            // openapi.yml 唔另存副本，直接用 web/openapi.yml。
            String fallback = path.equals("/.well-known/openapi.yml") ? "web/openapi.yml"
                    : "web/well-known" + path.substring("/.well-known".length());
            try {
                byte[] wellKnown = readAsset(fallback);
                if (wellKnown != null) {
                    writeResponse(out, 200, mimeType(path), wellKnown, keepAlive, true, headOnly);
                    return;
                }
            } catch (IOException ignored) {}
        }
        String assetPath = "web" + path;
        try {
            byte[] body = readAsset(assetPath);
            if (body == null) throw new IOException("not found: " + assetPath);
            // 過去完全不送 Cache-Control 標頭，使每個瀏覽器／WebView 都可自行對這些
            // .js/.css/.html 檔案套用啟發式快取——使用者確認的症狀：更新這個網頁 UI
            // 後（安裝新 APK），瀏覽器仍繼續提供 app-log.js 的舊快取副本，因此新後端
            // 確實送出的 WebSocket 事件（可見於原始事件日誌，該日誌本身由恰好沒變的
            // JS 驅動）從未抵達「新的」逐舵機讀數處理器，因為該處理器的程式碼還不在
            // 過期的快取檔案中。
            // 這個控制面板一律由裝置自己的 assets/ 即時提供（從不經 CDN，也從不打算
            // 離線快取），因此快取它沒有任何好處，卻有實際的壞處（每次更新後悄悄出現
            // 過期的 UI 邏輯）——明確禁止對每個靜態回應進行快取。
            writeResponse(out, 200, mimeType(path), body, keepAlive, true, headOnly);
        } catch (IOException notFound) {
            byte[] msg = ("Not found: " + path).getBytes(StandardCharsets.UTF_8);
            writeResponse(out, 404, "text/plain; charset=utf-8", msg, keepAlive, true, headOnly);
        }
    }

    /** assets 讀一次完成（不存在回 null，不拋，方便 fallback 鏈）。 */
    private byte[] readAsset(String assetPath) {
        InputStream is = null;
        try {
            is = assets.open(assetPath);
            return IOUtil.readAllBytes(is);
        } catch (IOException e) {
            return null;
        } finally {
            if (is != null) {
                try { is.close(); } catch (IOException ignored) {}
            }
        }
    }

    /** body 讀取（含上限）：正常回 byte[]，header 爛／超限回 null＝關線。 */
    private byte[] readBody(Socket socket, InputStream rawIn, Map<String, String> headers, String path)
            throws IOException {
        String lenStr = headers.get("content-length");
        if (lenStr == null) return new byte[0];
        int len;
        try {
            len = Integer.parseInt(lenStr.trim());
        } catch (NumberFormatException e) {
            // Content-Length 標頭格式錯誤——後面的本文無一可信（甚至連它有多少都不可
            // 信），因此直接關閉連線，而不是嘗試猜測／復原。
            return null;
        }
        // body 上限：len 來自客戶端 Content-Length，按 endpoint 收細（見 maxBodyFor）；
        // 超限回 413、預算滿回 503，然後關連線（body 未讀，不可以 keep-alive）。
        final int maxBody = maxBodyFor(path);
        if (len < 0 || len > maxBody) {
            Log.w(TAG, "Rejecting request with Content-Length=" + len + " (limit " + maxBody + " for " + path + ")");
            writeResponse(socket.getOutputStream(), new ApiResponse(413, "application/json; charset=utf-8",
                    JsonUtil.okFalse("request body too large (limit " + maxBody + " bytes)")), false);
            return null;
        }
        if (len == 0) return new byte[0];
        if (bodyInFlight.addAndGet(len) > MAX_INFLIGHT_BODY_BYTES) {
            bodyInFlight.addAndGet(-len);
            Log.w(TAG, "Rejecting request: in-flight body budget exhausted (Content-Length=" + len + ")");
            writeResponse(socket.getOutputStream(), new ApiResponse(503, "application/json; charset=utf-8",
                    JsonUtil.okFalse("server busy: too many large uploads in progress")), false);
            return null;
        }
        bodyReserved.set((long) len);
        // curl 等 client 對大 body 會先送 Expect: 100-continue 然後等 1 秒；長度同預算都通過先回 100。
        String expect = headers.get("expect");
        if (expect != null && expect.trim().equalsIgnoreCase("100-continue")) {
            OutputStream o = socket.getOutputStream();
            o.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            o.flush();
        }
        return IOUtil.readExactly(rawIn, len);
    }

    private static final Map<String, String> MIME = new HashMap<String, String>();
    static {
        MIME.put(".html", "text/html; charset=utf-8");
        MIME.put(".js", "application/javascript; charset=utf-8");
        MIME.put(".css", "text/css; charset=utf-8");
        MIME.put(".json", "application/json; charset=utf-8");
        MIME.put(".yml", "text/yaml; charset=utf-8");
        MIME.put(".yaml", "text/yaml; charset=utf-8");
        MIME.put(".png", "image/png");
        MIME.put(".svg", "image/svg+xml");
    }

    private static final Map<Integer, String> STATUS_TEXT = new HashMap<Integer, String>();
    static {
        STATUS_TEXT.put(200, "OK");
        STATUS_TEXT.put(400, "Bad Request");
        STATUS_TEXT.put(401, "Unauthorized");
        STATUS_TEXT.put(405, "Method Not Allowed");
        STATUS_TEXT.put(413, "Payload Too Large");
        STATUS_TEXT.put(503, "Service Unavailable");
        STATUS_TEXT.put(429, "Too Many Requests");
        STATUS_TEXT.put(404, "Not Found");
        STATUS_TEXT.put(500, "Internal Server Error");
        STATUS_TEXT.put(501, "Not Implemented");
        STATUS_TEXT.put(503, "Service Unavailable");
    }

    private static String mimeType(String path) {
        int dot = path.lastIndexOf('.');
        if (dot >= 0) {
            String t = MIME.get(path.substring(dot));
            if (t != null) return t;
        }
        return "application/octet-stream";
    }

    /** ApiResponse 版：附帶 extra headers（401 自動補 WWW-Authenticate，防漏寫）。 */
    static void writeResponse(OutputStream out, ApiResponse resp, boolean keepAlive)
            throws IOException {
        writeResponse(out, resp, keepAlive, false);
    }

    static void writeResponse(OutputStream out, ApiResponse resp, boolean keepAlive, boolean noCache)
            throws IOException {
        byte[] body = resp.body != null ? resp.body.getBytes(StandardCharsets.UTF_8) : new byte[0];
        String statusText = STATUS_TEXT.get(resp.status);
        if (statusText == null) statusText = "Error";
        StringBuilder header = new StringBuilder();
        header.append("HTTP/1.1 ").append(resp.status).append(' ').append(statusText).append("\r\n");
        header.append("Content-Type: ").append(resp.contentType).append("\r\n");
        header.append("Content-Length: ").append(body.length).append("\r\n");
        header.append("Access-Control-Allow-Origin: *\r\n");
        boolean hasWwwAuth = false;
        if (resp.headers != null) {
            for (Map.Entry<String, String> e : resp.headers.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                if ("WWW-Authenticate".equalsIgnoreCase(e.getKey())) hasWwwAuth = true;
                header.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        if (resp.status == 401 && !hasWwwAuth) {
            header.append("WWW-Authenticate: Bearer realm=\"panel\"\r\n");
        }
        if (noCache) {
            header.append("Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n");
            header.append("Pragma: no-cache\r\n");
        }
        header.append("Connection: ").append(keepAlive ? "keep-alive" : "close").append("\r\n");
        header.append("\r\n");
        out.write(header.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private static void writeResponse(OutputStream out, int status, String contentType, byte[] body, boolean keepAlive, boolean noCache)
            throws IOException {
        writeResponse(out, status, contentType, body, keepAlive, noCache, false);
    }

    /** headOnly＝回應 HEAD：標頭（含正確 Content-Length）照送，唔送 body。 */
    private static void writeResponse(OutputStream out, int status, String contentType, byte[] body, boolean keepAlive,
            boolean noCache, boolean headOnly) throws IOException {
        String statusText = STATUS_TEXT.get(status);
        if (statusText == null) statusText = "Error";
        StringBuilder header = new StringBuilder();
        header.append("HTTP/1.1 ").append(status).append(' ').append(statusText).append("\r\n");
        header.append("Content-Type: ").append(contentType).append("\r\n");
        header.append("Content-Length: ").append(body.length).append("\r\n");
        header.append("Access-Control-Allow-Origin: *\r\n");
        if (noCache) {
            // 原因見上方 serveStatic() 的 javadoc 註解——涵蓋 index.html 及其引用的每
            // 個 app-*.js／style.css，另外也包括 404 本文，以求完整。
            header.append("Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n");
            header.append("Pragma: no-cache\r\n");
        }
        header.append("Connection: ").append(keepAlive ? "keep-alive" : "close").append("\r\n");
        header.append("\r\n");
        out.write(header.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (!headOnly) out.write(body);
        out.flush();
    }

    /**
     * 直接從原始 socket 串流一次讀一個位元組，讀取以 CRLF 或 LF 結尾的一行，
     * 不做任何內部預讀緩衝。比 BufferedReader 慢，但會讓串流恰好停在該行結束
     * 之處——這是必要的，使隨後的 WebSocket 升級能看到正確的第一個幀位元組。
     * 若在尚未讀到任何資料時遇到 EOF 則回傳 null。
     */
    private static String readHttpLine(InputStream in) throws IOException {
        return readHttpLine(in, MAX_REQUEST_LINE_CHARS, true);
    }

    private static String readHttpLine(InputStream in, int maxChars) throws IOException {
        return readHttpLine(in, maxChars, false);
    }

    /** request line 上限（與 header 行一致 8 KiB）；超出就當異常斷線，避免無限長一行吃記憶體。 */
    private static final int MAX_REQUEST_LINE_CHARS = 8192;

    /** request line 超長：屬客戶端異常（掃描／惡意），只記一行 warn，不必 error stack。 */
    private static final class RequestLineTooLongException extends IOException {
        RequestLineTooLongException() {
            super("http request line too long");
        }
    }

    private static String readHttpLine(InputStream in, int maxChars, boolean failOnOverflow) throws IOException {
        ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(128);
        int b;
        boolean sawAny = false;
        while ((b = in.read()) != -1) {
            sawAny = true;
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                if (lineBuf.size() < maxChars) lineBuf.write(b);
                else if (failOnOverflow) throw new RequestLineTooLongException();
            }
        }
        if (!sawAny) {
            return null;
        }
        return new String(lineBuf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    /** log 用 query 脫敏：token/uuid/value(xiaozhi token・UUID 寫入) 等不落 logcat。 */
    private static String redactQuery(String qs) {
        if (qs == null || qs.isEmpty()) return qs;
        StringBuilder sb = new StringBuilder();
        for (String pair : qs.split("&")) {
            if (sb.length() > 0) sb.append('&');
            int idx = pair.indexOf('=');
            String k = idx >= 0 ? pair.substring(0, idx) : pair;
            String kl = k.toLowerCase(java.util.Locale.US);
            if (kl.contains("token") || kl.contains("uuid") || kl.equals("value")
                    || kl.contains("secret") || kl.contains("pass") || kl.contains("psk")
                    // 實驗 tab 面板 token：panel_token 含 "token" 已中，current（舊值）要另加。
                    || kl.equals("current") || kl.equals("panel_token")
                    || kl.equals("url") || kl.equals("wsurl") || kl.equals("deviceid")) {
                sb.append(k).append('=').append("***");
            } else {
                sb.append(pair);
            }
        }
        return sb.toString();
    }

    private static Map<String, String> parseQuery(String qs) {        Map<String, String> map = new HashMap<>();
        if (qs == null || qs.isEmpty()) {
            return map;
        }
        for (String pair : qs.split("&")) {
            int idx = pair.indexOf('=');
            try {
                if (idx >= 0) {
                    String k = java.net.URLDecoder.decode(pair.substring(0, idx), "UTF-8");
                    String v = java.net.URLDecoder.decode(pair.substring(idx + 1), "UTF-8");
                    map.put(k, v);
                } else {
                    map.put(java.net.URLDecoder.decode(pair, "UTF-8"), "");
                }
            } catch (Exception e) {
                // 爛參數記一行 debug。
                android.util.Log.d(TAG, "parseQuery dropped pair: " + pair);
            }
        }
        return map;
    }
}


