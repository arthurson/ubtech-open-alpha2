package com.open.alpha2;

import android.os.Build;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 實作小智（XiaoZhi）OTA／裝置啟用的 HTTP 協定——這一步
 * 發生在 XiaozhiClient 的 WebSocket 連線「之前」，並非取代它。
 *
 * 在執行官方韌體的真實 ESP32 裝置上，開機後它做的第一件事
 * 就是對「check version」HTTP 端點發出 POST；伺服器回傳的 JSON 會告訴
 * 裝置它是否已綁定 xiaozhi.me 帳號，若尚未綁定，則交回
 * 一組簡短的數字「啟用碼」，裝置預期要把它唸出來，讓人
 * 可將其輸入 https://xiaozhi.me/console/ 以將裝置綁定到自己的帳號。只有在
 * 綁定完成「之後」，伺服器的回應才會開始包含 XiaozhiClient 所需的實際
 * WebSocket url／權杖——這些從來不是人要自己輸入的東西；
 * 它們是由這個 HTTP 往返配發的。
 *
 * 此類別是 xiaozhi-esp32 的 main/ota.cc
 * （Ota::CheckVersion() / Ota::Activate()）的 Android 應用程式對應版本，已調整以配合本專案既有的
 * zero-third-party-dependency style (java.net.HttpURLConnection + org.json, matching
 * XiaozhiClient 自己的工具選擇），而不是引入 OkHttp。
 *
 * 用來建構它的協定參考點：
 *  - github.com/78/xiaozhi-esp32 中的 main/ota.cc／main/ota.h（CheckVersion() 請求
 *    標頭與回應 JSON 形狀：firmware/mqtt/websocket/activation/server_time）。
 *  - github.com/xuan2261/r1-xiaozhi 對同一流程有文件記載的 Android 重新實作
 *    （POST {ota_url}/activate，帶 serial_number/challenge/hmac；等待
 *    使用者在網站輸入驗證碼時為 HTTP 202，綁定後為 HTTP 200）。
 *
 * 此裝置沒有安全元件／硬體 HMAC 金鑰，因此隨啟用請求送出的「hmac」欄位
 * 一律為空——官方伺服器依文件會接受
 * 沒有它的裝置（沒有真實金鑰材料，此類別無法捏造出
 * 有意義的 HMAC，因此誠實地送出空值
 * 比自行發明一個更好）。
 */
public class XiaozhiOtaClient {
    private static final String TAG = "XiaozhiOtaClient";

    /** 官方預設的 OTA 端點——與 xiaozhi-esp32 韌體預設附帶的相同
     * （api.tenclass.net 屬於 Tenclass，即 xiaozhi.me 服務背後的公司）。目前
     * 不可透過本應用程式的 UI 設定：操作這台機器人的人已確認預設值對其
     * xiaozhi.me 帳號是正確的，而將它公開為可編輯的原始欄位，有人貼上看似合
     * 理卻錯誤的 URL、而本應用程式又無法檢查其合理性的風險。 */
    public static final String DEFAULT_OTA_URL = "https://api.tenclass.net/xiaozhi/ota/";

    private static final int HTTP_TIMEOUT_MS = 10_000;
    private static final int ACTIVATE_POLL_INTERVAL_MS = 3_000;

    /** 成功的 CheckVersion() 呼叫結果。{needsActivation-with-code,
     * alreadyActivated-with-websocket} 兩者中只有一個是有意義地被填入的，對
     * 應 ota.cc 自己的分支（「activation」JSON 區塊只在裝置尚未綁定時存在；
     * 「websocket」只有在已綁定後才存在／完整）。 */
    public static final class CheckVersionResult {
        public final boolean needsActivation;
        public final String activationMessage; // 伺服器給人看的提示
        public final String activationCode;    // 要念出／顯示的驗證碼，例如「12345」
        public final String activationChallenge; // 要在 activate() 中回傳的不透明權杖
        public final long activationTimeoutMs;
        public final String websocketUrl;   // 僅在已啟用時才非 null
        public final String websocketToken; // 僅在已啟用時才非 null

        private CheckVersionResult(boolean needsActivation, String activationMessage,
                                    String activationCode, String activationChallenge,
                                    long activationTimeoutMs, String websocketUrl,
                                    String websocketToken) {
            this.needsActivation = needsActivation;
            this.activationMessage = activationMessage;
            this.activationCode = activationCode;
            this.activationChallenge = activationChallenge;
            this.activationTimeoutMs = activationTimeoutMs;
            this.websocketUrl = websocketUrl;
            this.websocketToken = websocketToken;
        }
    }

    /** 已完成（已綁定）的啟用輪詢結果——只有在使用者於 xiaozhi.me 輸入驗證碼之
     * 後才會出現的 websocket 設定。 */
    public static final class ActivationResult {
        public final String websocketUrl;
        public final String websocketToken;
        ActivationResult(String websocketUrl, String websocketToken) {
            this.websocketUrl = websocketUrl;
            this.websocketToken = websocketToken;
        }
    }

    private final String otaUrl;
    private final String deviceId;
    private final String clientId;

    public XiaozhiOtaClient(String otaUrl, String deviceId, String clientId) {
        this.otaUrl = otaUrl;
        this.deviceId = deviceId;
        this.clientId = clientId;
    }

    /** 阻塞式 HTTP 呼叫——請在主執行緒之外執行（與本應用程式其餘的
     * handleXiaozhiApi() 端點一致，它們已在 HttpServer 自己的執行緒池執行緒
     * 上執行，而非 UI 執行緒）。 */
    public CheckVersionResult checkVersion() throws IOException {
        JSONObject body = buildDeviceInfoBody();
        JSONObject response = postJson(otaUrl, body);

        JSONObject activation = response.optJSONObject("activation");
        JSONObject websocket = response.optJSONObject("websocket");

        if (activation != null) {
            return new CheckVersionResult(
                    true,
                    activation.optString("message", null),
                    activation.optString("code", null),
                    activation.optString("challenge", null),
                    activation.optLong("timeout_ms", 30_000L),
                    null, null);
        }
        if (websocket != null) {
            String url = websocket.optString("url", null);
            String token = websocket.optString("token", null);
            if (url != null && token != null) {
                return new CheckVersionResult(false, null, null, null, 0, url, token);
            }
        }
        // 伺服器有回應，但兩個區塊都沒有包含——視為協定形狀錯誤，而不是悄悄回傳一
        // 個呼叫端會誤讀為「已啟用但憑證為 null」的結果。
        throw new IOException("OTA check_version response had neither 'activation' nor a complete 'websocket' block: "
                + response.toString());
    }

    /** 輪詢 activate 端點，直到使用者在 xiaozhi.me 輸入 activationCode（HTTP
     * 200 並帶有 websocket 區塊）、伺服器明確拒絕它，或 timeoutMs 已過。阻塞
     * ——與 checkVersion() 相同的執行緒期望。
     *
     * HTTP 語意依 r1-xiaozhi 重新實作的筆記：202（或任何非 200／非錯誤的狀態）
     * 表示「仍在等待使用者」，200 表示已綁定。此類別將重複逾時以外的任何 4xx
     * ／5xx 視為致命，而不是無限重試，因為持續的用戶端錯誤（例如過期的
     * challenge）不會因為更用力地輪詢而自行解決。 */
    public ActivationResult pollActivation(String challenge, long timeoutMs,
                                            PollCallback callback) throws IOException {
        String activateUrl = otaUrl.endsWith("/") ? otaUrl + "activate" : otaUrl + "/activate";
        long deadline = System.currentTimeMillis() + timeoutMs;
        int attempt = 0;
        // 2026-08 修正: 真機證實的 bug - 之前單次 postJsonWithStatus() 拋出的
        // IOException (包括這裡最常見的 java.net.SocketTimeoutException: Read
        // timed out) 會直接向上拋出, 讓整個 pollActivation() 立刻失敗, 即使
        // deadline (由 server 告訴我們的整個配對流程總時限, 通常是幾分鐘, 用來
        // 等用戶有時間去 xiaozhi.me 打開網頁、登入、輸入配對碼) 還有大把時間未到。
        // 單次 HTTP request 用的 HTTP_TIMEOUT_MS (10 秒) 本來是設計給一般 request
        // (checkVersion 這類) 用的合理逾時值, 但輪詢期間網路短暫波動/server 這次
        // response 慢了一點 (10 秒都常見, 尤其是 mobile network) 就完全有可能觸發
        // 這個逾時 - 真機 logcat 見到配對碼剛出現 10 秒左右就 "Read timed out",
        // 用戶連打開 xiaozhi.me 網站的時間都還不夠就已經失敗了, 讓用戶感覺「binding
        // 不到」。這裡將暫時性的網路 IOException 在 loop 裡面捕捉、log 下來、當一次
        // 「這輪沒拿到結果」處理, 跟著正常流程 sleep 完再試試一輪, 只有在
        // deadline 真正到了都還是拿不到結果才真正失敗。4xx/5xx fatal error (見
        // 下面 result.statusCode >= 400 那個 branch) 不受這個改動影響, 依然是
        // 立刻失敗, 因為那些代表 server 明確拒絕了, 重試也沒用。
        IOException lastTransientError = null;

        while (System.currentTimeMillis() < deadline) {
            attempt++;
            if (callback != null) callback.onPoll(attempt);

            JSONObject body = new JSONObject();
            try {
                body.put("challenge", challenge);
                body.put("hmac", ""); // 此硬體上沒有安全元件——見類別 javadoc
            } catch (JSONException e) {
                throw new IOException("failed to build activate request body", e);
            }

            PostResult result;
            try {
                result = postJsonWithStatus(activateUrl, body);
            } catch (IOException e) {
                lastTransientError = e;
                try {
                    Thread.sleep(ACTIVATE_POLL_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted while polling for activation");
                }
                continue;
            }
            if (result.statusCode == 200) {
                JSONObject websocket = result.body != null ? result.body.optJSONObject("websocket") : null;
                if (websocket != null) {
                    String url = websocket.optString("url", null);
                    String token = websocket.optString("token", null);
                    if (url != null && token != null) {
                        return new ActivationResult(url, token);
                    }
                }
                // 已綁定（200）但回應未帶 websocket 設定——退回重新呼叫 checkVersion()，
                // 依協定它現在應會回報已啟用並帶有相同的資訊。
                CheckVersionResult recheck = checkVersion();
                if (!recheck.needsActivation && recheck.websocketUrl != null) {
                    return new ActivationResult(recheck.websocketUrl, recheck.websocketToken);
                }
                throw new IOException("activate returned 200 but no websocket config was available "
                        + "(neither in the activate response nor a follow-up check_version)");
            }
            if (result.statusCode >= 400 && result.statusCode != 404) {
                // 404 刻意不放進「致命」類別：曾觀察到某些伺服器版本在 challenge 仍待處
                // 理時回應 404，而不是乾淨的 202——將其視為可重試，可避免在這些情況下誤判
                // 為致命而中止。其他任何 4xx／5xx（401、400、410 challenge 過期、500）都
                // 視為無法復原。
                throw new IOException("activation rejected by server (HTTP " + result.statusCode + "): "
                        + (result.body != null ? result.body.toString() : "<no body>"));
            }
            try {
                Thread.sleep(ACTIVATE_POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while polling for activation");
            }
        }
        if (lastTransientError != null) {
            throw new IOException("timed out waiting for activation (code was never entered on xiaozhi.me within "
                    + timeoutMs + "ms; last transient error: " + lastTransientError.getMessage() + ")", lastTransientError);
        }
        throw new IOException("timed out waiting for activation (code was never entered on xiaozhi.me within "
                + timeoutMs + "ms)");
    }

    public interface PollCallback {
        void onPoll(int attemptNumber);
    }

    // ---------------- HTTP 管線 ----------------

    private static final class PostResult {
        final int statusCode;
        final JSONObject body; // 若回應不是有效的 JSON（例如空的 202 本文）則為 null
        PostResult(int statusCode, JSONObject body) {
            this.statusCode = statusCode;
            this.body = body;
        }
    }

    private JSONObject postJson(String url, JSONObject body) throws IOException {
        PostResult result = postJsonWithStatus(url, body);
        if (result.statusCode != 200) {
            throw new IOException("OTA server returned HTTP " + result.statusCode + ": "
                    + (result.body != null ? result.body.toString() : "<no body>"));
        }
        if (result.body == null) {
            throw new IOException("OTA server returned HTTP 200 with a non-JSON/empty body");
        }
        return result.body;
    }

    private PostResult postJsonWithStatus(String urlStr, JSONObject body) throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            NetLog.out("xiaozhi-ota", urlStr);
            conn = (HttpURLConnection) url.openConnection();
            // 部份 Android 5.1 機出廠 CA store 沒收錄 api.tenclass.net 現用那條
            // 憑證鏈的根, 會在這句 openConnection() 之後、實際發送 request 的時候
            // 撞 CertPathValidatorException - 用 XiaozhiTrustAllSsl 幫這個
            // HttpsURLConnection 裝回一個全信任的 SSLSocketFactory (詳見那個
            // class 的 javadoc)。如果 urlStr 不是 https:// (例如自訂 OTA URL
            // 打了 http://), applyTrustAll() 見到不是 HttpsURLConnection 會
            // 什麼都不做。
            XiaozhiTrustAllSsl.applyTrustAll(conn);
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(HTTP_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/json");
            // 標頭依 ota.cc／r1-xiaozhi 重新實作的筆記——Device-Id 是這台機器人持久保
            // 存的 UUID（見 MainActivity#getXiaozhiDeviceId()；真實 ESP32 韌體在此使
            // 用其 WiFi MAC，但如 XiaozhiClient 自己的 javadoc 所述，本應用程式在
            // WebSocket 握手中已做了這個替換，而 OTA 端點需要與 XiaozhiClient 所用
            // 「相同」的識別碼，伺服器才會在兩次呼叫之間認出是同一台裝置）。
            conn.setRequestProperty("Device-Id", deviceId);
            conn.setRequestProperty("Client-Id", clientId);
            conn.setRequestProperty("Activation-Version", "2");

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(payload.length);
            OutputStream os = conn.getOutputStream();
            try {
                os.write(payload);
                os.flush();
            } finally {
                os.close();
            }

            int status = conn.getResponseCode();
            InputStream is = (status >= 200 && status < 300) ? conn.getInputStream() : conn.getErrorStream();
            String responseText = is != null ? readFully(is) : "";
            JSONObject responseJson = null;
            if (!responseText.trim().isEmpty()) {
                try {
                    responseJson = new JSONObject(responseText);
                } catch (JSONException e) {
                    Log.w(TAG, "Non-JSON response body from " + urlStr + " (status " + status + "): "
                            + responseText.substring(0, Math.min(200, responseText.length())));
                }
            }
            return new PostResult(status, responseJson);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readFully(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = in.read(chunk)) != -1) {
            buf.write(chunk, 0, n);
        }
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    /** check_version POST 的極簡裝置資訊本文。真實 ESP32 韌體會送出豐富許多的
     * payload（board.GetJson()：晶片型號、flash 大小、分割表等），這個
     * Android 應用程式沒有對應的東西——伺服器依文件只「要求」用 Device-Id／
     * Client-Id 標頭來識別是哪台裝置在詢問，因此這裡只放本應用程式能誠實填入
     * 的欄位，而不是捏造不適用的硬體細節。 */
    private JSONObject buildDeviceInfoBody() throws IOException {
        try {
            JSONObject body = new JSONObject();
            JSONObject application = new JSONObject();
            application.put("version", "2.4");
            // 相當於「board.type」——將此識別為 open-alpha2 專案，而非真正的 ESP32 開
            // 發板，以防伺服器日後想依此分支（例如略過 ESP32 專屬的韌體 OTA 提供，這
            // 在此處毫無意義，因為本應用程式不以這種方式自我更新）。
            application.put("name", "open-alpha2");
            body.put("application", application);
            JSONObject board = new JSONObject();
            board.put("type", "android");
            board.put("name", "open-alpha2");
            board.put("android_sdk_int", Build.VERSION.SDK_INT);
            body.put("board", board);
            return body;
        } catch (JSONException e) {
            throw new IOException("failed to build check_version request body", e);
        }
    }
}

