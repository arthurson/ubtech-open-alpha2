package com.open.alpha2;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.util.Log;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 小智設定層：OTA 自架 server / MCP 開關 / TTS 引擎 / 自動連接。
 */
public final class XiaozhiConfig {
    private static final String TAG = "XiaozhiConfig";

    /** 自訂小智 server 設定 - 開關開了才用 PREF_XIAOZHI_OTA_URL, 關了就跟回
     *  XiaozhiOtaClient.DEFAULT_OTA_URL (官方 api.tenclass.net)。見
     *  handleXiaozhiApi() 的 "ota_config/get"/"ota_config/set" case 和
     *  runXiaozhiActivationFlow() 怎麼讀這個設定。 */
    public static final String PREF_XIAOZHI_OTA_CUSTOM_ENABLED = "xiaozhi_ota_custom_enabled";
    public static final String PREF_XIAOZHI_OTA_URL = "xiaozhi_ota_url";
    // 自架 server 未必跟足官方協議形狀 (OTA response 夾著
    // websocket url/token 一起送回來) - 有些自架方案要用戶自己手動填這幾樣東西。
    // 全部留空 = 跟回自動流程 (由 OTA response 拿); 有填就用來覆寫對應的自動值。
    // 只有在 PREF_XIAOZHI_OTA_CUSTOM_ENABLED 開了的時候才讀這幾個, 和 OTA URL
    // 本身一起收在同一個「自訂小智 server」開關底下。
    public static final String PREF_XIAOZHI_WS_URL_OVERRIDE = "xiaozhi_ws_url_override";
    public static final String PREF_XIAOZHI_DEVICE_ID_OVERRIDE = "xiaozhi_device_id_override";
    public static final String PREF_XIAOZHI_TOKEN_OVERRIDE = "xiaozhi_token_override";
    /** 自架 server 用自簽證書時才開；官方 server 一律驗證。 */
    public static final String PREF_XIAOZHI_INSECURE_TLS = "xiaozhi_insecure_tls";
    // MCP tool 個別 enable/disable 設定。總開關預設 true (保持現有
    // 行為 - 已經在用的人不應該因為這個功能上線而工具突然全部消失)。
    // disabled tool 清單預設空 (也就是全部 enabled), 用逗號分隔的 tool name 儲存
    // 在同一個 SharedPreferences, 用 name 不用 index 是因為 tool 清單本身會隨版本
    // 增減, index 會漂移, name 才是穩定的 identity。
    public static final String PREF_XIAOZHI_MCP_ENABLED = "xiaozhi_mcp_enabled";
    public static final String PREF_XIAOZHI_MCP_DISABLED_TOOLS = "xiaozhi_mcp_disabled_tools";
    // 見 getTtsEngine() 的 javadoc。
    public static final String PREF_XIAOZHI_TTS_ENGINE = "xiaozhi_tts_engine";
    /** 開機語音模式三選一（實驗 tab 卡，見 boot_voice/get|set）：off＝什麼都不自動起、
     *  xiaozhi＝開app自動連接小智、vosk＝開app自動載 model 起 Vosk 聆聽。預設 off。 */
    public static final String PREF_BOOT_VOICE_MODE = "boot_voice_mode";
    public static final String BOOT_VOICE_OFF = "off";
    public static final String BOOT_VOICE_XIAOZHI = "xiaozhi";
    public static final String BOOT_VOICE_VOSK = "vosk";
    /** 舊版小智 tab「開app自動連接」boolean（已由上面三態取代）。key 保留只為
     *  開機遷移：未存過新值、舊值是 true 就當 xiaozhi 並寫回去，之後不再讀。 */
    public static final String PREF_XIAOZHI_AUTO_CONNECT = "xiaozhi_auto_connect";
    /** 小智 TTS「start」時的隨機填充手勢（見 XiaozhiBridge TtsStateListener）。
     * 預設為 true，維持舊行為。false = TTS 開始時只點亮嘴部 LED，機器人不動。
     * 見 filler_action/get|set。 */
    public static final String PREF_XIAOZHI_TTS_FILLER_ACTION_ENABLED = "xiaozhi_tts_filler_action_enabled";

    /** OTA 自架設定快照 (activation / vision 讀一次取齊，不用逐個 key 查)。 */
    public static final class OtaConfig {
        public final boolean customEnabled;
        public final String otaUrl;
        public final String wsUrl;
        public final String deviceId;
        public final String token;
        public final boolean insecureTls;
        OtaConfig(boolean customEnabled, String otaUrl, String wsUrl, String deviceId, String token,
                boolean insecureTls) {
            this.insecureTls = insecureTls;
            this.customEnabled = customEnabled;
            this.otaUrl = otaUrl;
            this.wsUrl = wsUrl;
            this.deviceId = deviceId;
            this.token = token;
        }
    }

    private final Context appContext;
    // 小智 tab 的 TTS 輸出引擎選擇 - "xiaozhi" (預設) 也就是維持原本行為 (server
    // 送 opus 過來, XiaozhiAudioController 解碼播放); 選 "android" 就完全靜音
    // 那段 opus, 改用本地 speech/tts (Android 內置) 逐句讀出小智回覆。
    // 用 SharedPreferences 持久化, 跨重啟記得住選了哪個。
    // 舊值 "iflytek"/"nuance" 已移除 (機身已無此兩引擎, 選中只會靜音) -
    // 開機讀到舊值會遷移到 "xiaozhi", tts_config/set 會直接拒收舊值。
    private volatile String xiaozhiTtsEngine = "xiaozhi";

    public XiaozhiConfig(Context context) {
        this.appContext = context.getApplicationContext();
        // 讀取上次選定的 TTS 引擎, 如果沒有存過就用預設值 "xiaozhi" (原本行為,
        // 不靜音)。舊版本存落的 "iflytek"/"nuance" 已無對應引擎, 一律遷移到
        // "xiaozhi" 並寫回去, 不是隊列會經 speech/tts 打去死 binder 全程靜音。
        xiaozhiTtsEngine = prefs().getString(PREF_XIAOZHI_TTS_ENGINE, "xiaozhi");
        if (!"xiaozhi".equals(xiaozhiTtsEngine) && !"android".equals(xiaozhiTtsEngine)) {
            Log.i(TAG, "migrate legacy xiaozhiTtsEngine " + xiaozhiTtsEngine + " -> xiaozhi");
            xiaozhiTtsEngine = "xiaozhi";
            prefs().edit().putString(PREF_XIAOZHI_TTS_ENGINE, "xiaozhi").apply();
        }
    }

    private SharedPreferences prefs() {
        return appContext.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE);
    }

    public String getTtsEngine() {
        return xiaozhiTtsEngine;
    }

    public OtaConfig getOtaConfig() {
        SharedPreferences p = prefs();
        boolean customEnabled = p.getBoolean(PREF_XIAOZHI_OTA_CUSTOM_ENABLED, false);
        return new OtaConfig(
                customEnabled,
                customEnabled ? p.getString(PREF_XIAOZHI_OTA_URL, XiaozhiOtaClient.DEFAULT_OTA_URL)
                        : XiaozhiOtaClient.DEFAULT_OTA_URL,
                customEnabled ? p.getString(PREF_XIAOZHI_WS_URL_OVERRIDE, "") : "",
                customEnabled ? p.getString(PREF_XIAOZHI_DEVICE_ID_OVERRIDE, "") : "",
                customEnabled ? p.getString(PREF_XIAOZHI_TOKEN_OVERRIDE, "") : "",
                customEnabled && p.getBoolean(PREF_XIAOZHI_INSECURE_TLS, false));
    }

    /** 開機語音模式（off/xiaozhi/vosk），帶舊 boolean 遷移，未存過一律 off。 */
    public String getBootVoiceMode() {
        try {
            String mode = prefs().getString(PREF_BOOT_VOICE_MODE, null);
            if (mode == null) {
                boolean legacy = prefs().getBoolean(PREF_XIAOZHI_AUTO_CONNECT, false);
                mode = legacy ? BOOT_VOICE_XIAOZHI : BOOT_VOICE_OFF;
                prefs().edit().putString(PREF_BOOT_VOICE_MODE, mode).apply();
            }
            if (!BOOT_VOICE_OFF.equals(mode) && !BOOT_VOICE_XIAOZHI.equals(mode)
                    && !BOOT_VOICE_VOSK.equals(mode)) {
                mode = BOOT_VOICE_OFF;
            }
            return mode;
        } catch (Exception e) {
            return BOOT_VOICE_OFF;
        }
    }

    /** 小智 TTS 填充手勢開關，預設為 true。 */
    public boolean isTtsFillerActionEnabled() {
        try {
            return prefs().getBoolean(PREF_XIAOZHI_TTS_FILLER_ACTION_ENABLED, true);
        } catch (Exception e) {
            return true;
        }
    }

    public boolean isAutoConnectEnabled() {
        return BOOT_VOICE_XIAOZHI.equals(getBootVoiceMode());
    }

    /** MCP tool enable/disable 設定的讀寫 helper - 逗號分隔的 disabled tool name
     *  清單。isMcpToolEnabled() 供 listTools()/callTool() 共用: listTools() 用來
     *  過濾哪些 tool 出現在回應中, callTool() 用來擋下一個已經 disabled 但 LLM
     *  手上還持有舊 tool 清單、嘗試照樣呼叫的情況。
     *  這台機器永遠對外暴露 MCP 工具 (逐項 enable/disable 不變), isMcpEnabled() 恆常
     *  回傳 true。PREF_XIAOZHI_MCP_ENABLED 這個 pref key 保留在常數和
     *  mcp_config/set 的寫入路徑裡沒有拆掉, 純粹是為了相容舊有經由 query string
     *  直接打 API 的呼叫方式, 但不會再影響實際行為。 */
    public boolean isMcpEnabled() {
        return true;
    }

    public Set<String> getMcpDisabledToolNames() {
        String csv = prefs().getString(PREF_XIAOZHI_MCP_DISABLED_TOOLS, "");
        Set<String> disabled = new HashSet<>();
        if (!csv.isEmpty()) {
            for (String name : csv.split(",")) {
                String trimmed = name.trim();
                if (!trimmed.isEmpty()) disabled.add(trimmed);
            }
        }
        return disabled;
    }

    public boolean isMcpToolEnabled(String toolName, Set<String> disabledNames) {
        return isMcpEnabled() && !disabledNames.contains(toolName);
    }

    public static boolean isMacShaped(String s) {
        return s != null && s.matches("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$");
    }

    public HttpServer.ApiResponse otaConfigGet() {
        SharedPreferences p = prefs();
        boolean customEnabled = p.getBoolean(PREF_XIAOZHI_OTA_CUSTOM_ENABLED, false);
        String customUrl = p.getString(PREF_XIAOZHI_OTA_URL, "");
        String wsUrlOverride = p.getString(PREF_XIAOZHI_WS_URL_OVERRIDE, "");
        String deviceIdOverride = p.getString(PREF_XIAOZHI_DEVICE_ID_OVERRIDE, "");
        String tokenOverride = p.getString(PREF_XIAOZHI_TOKEN_OVERRIDE, "");
        return HttpServer.ApiResponse.ok("{\"ok\":true,"
                + "\"customEnabled\":" + customEnabled + ","
                + "\"insecureTls\":" + p.getBoolean(PREF_XIAOZHI_INSECURE_TLS, false) + ","
                + "\"customUrl\":\"" + MainActivity.jsonSafe(customUrl) + "\","
                + "\"defaultUrl\":\"" + MainActivity.jsonSafe(XiaozhiOtaClient.DEFAULT_OTA_URL) + "\","
                + "\"wsUrlOverride\":\"" + MainActivity.jsonSafe(wsUrlOverride) + "\","
                + "\"deviceIdOverride\":\"" + MainActivity.jsonSafe(deviceIdOverride) + "\","
                + "\"tokenOverride\":\"" + MainActivity.jsonSafe(tokenOverride) + "\"}");
    }

    public HttpServer.ApiResponse otaConfigSet(Map<String, String> query, boolean connected) {
        // 自架 server 未必跟足官方協議形狀：開放 wsUrl/deviceId/token 三個可選 override，
        // 留空就繼續走原本「只有 OTA URL, 其餘自動」那條路。
        boolean enabled = ApiValidator.requireBoolean(query, "enabled");
        String url = ApiValidator.optionalNullable(query, "url");
        String wsUrlOverride = ApiValidator.optionalNullable(query, "wsUrl");
        String deviceIdOverride = ApiValidator.optionalNullable(query, "deviceId");
        String tokenOverride = ApiValidator.optionalNullable(query, "token");
        String insecureRaw = ApiValidator.optionalNullable(query, "insecureTls");
        // 沒帶＝保留原值
        Boolean insecureTls = insecureRaw == null ? null
                : Boolean.valueOf(ApiValidator.requireBoolean(query, "insecureTls"));
        if (enabled) {
            if (url == null) {
                throw new IllegalArgumentException("url is required when enabled=true");
            }
            url = url.trim();
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                throw new IllegalArgumentException("url must start with http:// or https://");
            }
            // 自訂 http 明文會送 token 明文，留警告（不擋：LAN 自架 server 合理）。
            if (url.startsWith("http://")) {
                android.util.Log.w("XiaozhiConfig", "custom OTA url is plain http (token 明文，限可信 LAN)");
            }
            if (wsUrlOverride != null) {
                String trimmed = wsUrlOverride.trim();
                if (!trimmed.startsWith("ws://") && !trimmed.startsWith("wss://")) {
                    throw new IllegalArgumentException("wsUrl must start with ws:// or wss://");
                }
            }
            if (deviceIdOverride != null && !isMacShaped(deviceIdOverride.trim())) {
                throw new IllegalArgumentException(
                        "deviceId must look like a MAC address, e.g. aa:bb:cc:dd:ee:ff");
            }
            if (connected) {
                return HttpServer.ApiResponse.error("disconnect from XiaoZhi first before changing the server");
            }
        }
        SharedPreferences.Editor editor = prefs().edit();
        editor.putBoolean(PREF_XIAOZHI_OTA_CUSTOM_ENABLED, enabled);
        if (url != null) editor.putString(PREF_XIAOZHI_OTA_URL, url);
        if (wsUrlOverride != null) editor.putString(PREF_XIAOZHI_WS_URL_OVERRIDE, wsUrlOverride.trim());
        if (deviceIdOverride != null) editor.putString(PREF_XIAOZHI_DEVICE_ID_OVERRIDE, deviceIdOverride.trim());
        if (tokenOverride != null) editor.putString(PREF_XIAOZHI_TOKEN_OVERRIDE, tokenOverride.trim());
        if (insecureTls != null) editor.putBoolean(PREF_XIAOZHI_INSECURE_TLS, insecureTls);
        editor.apply();
        return HttpServer.ApiResponse.okTrue();
    }

    public HttpServer.ApiResponse mcpConfigGet() {
        Set<String> disabledNames = getMcpDisabledToolNames();
        org.json.JSONArray disabledArr = new org.json.JSONArray();
        for (String n : disabledNames) disabledArr.put(n);
        try {
            org.json.JSONObject result = new org.json.JSONObject();
            result.put("ok", true);
            result.put("mcpEnabled", isMcpEnabled());
            result.put("disabledTools", disabledArr);
            return HttpServer.ApiResponse.ok(result.toString());
        } catch (org.json.JSONException e) {
            return HttpServer.ApiResponse.error("failed to build config: " + e.getMessage());
        }
    }

    public HttpServer.ApiResponse mcpConfigSet(Map<String, String> query) {
        // 兩種用法, 依 query 帶的參數而定:
        //   ?enabled=true|false                  -> 設總開關
        //   ?tool=<name>&enabled=true|false       -> 設單一 tool
        String toolName = ApiValidator.optionalNullable(query, "tool");
        boolean enabled = ApiValidator.requireBoolean(query, "enabled");
        SharedPreferences.Editor mcpEditor = prefs().edit();
        if (toolName == null || toolName.isEmpty()) {
            mcpEditor.putBoolean(PREF_XIAOZHI_MCP_ENABLED, enabled);
        } else {
            Set<String> disabledNames = getMcpDisabledToolNames();
            if (enabled) {
                disabledNames.remove(toolName);
            } else {
                disabledNames.add(toolName);
            }
            mcpEditor.putString(PREF_XIAOZHI_MCP_DISABLED_TOOLS,
                    TextUtils.join(",", disabledNames));
        }
        mcpEditor.apply();
        return HttpServer.ApiResponse.okTrue();
    }

    // 見 getTtsEngine() 的 javadoc。engine 值: "xiaozhi" (預設,
    // server 送 opus 播放) | "android" (靜音 opus, 改用本地 Android TTS
    // 讀出)。"iflytek"/"nuance" 已移除, 直接拒收。
    public HttpServer.ApiResponse ttsConfigGet() {
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"engine\":\""
                + MainActivity.jsonSafe(xiaozhiTtsEngine) + "\"}");
    }

    public HttpServer.ApiResponse ttsConfigSet(Map<String, String> query) {
        String engine = ApiValidator.requireXiaozhiTtsEngine(query);
        xiaozhiTtsEngine = engine;
        prefs().edit().putString(PREF_XIAOZHI_TTS_ENGINE, engine).apply();
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"engine\":\"" + MainActivity.jsonSafe(engine) + "\"}");
    }

    public HttpServer.ApiResponse fillerActionGet() {
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"enabled\":"
                + isTtsFillerActionEnabled() + "}");
    }

    public HttpServer.ApiResponse fillerActionSet(Map<String, String> query) {
        boolean enabled = ApiValidator.requireBoolean(query, "enabled");
        prefs().edit().putBoolean(PREF_XIAOZHI_TTS_FILLER_ACTION_ENABLED, enabled).apply();
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"enabled\":" + enabled + "}");
    }

    public HttpServer.ApiResponse bootVoiceGet() {
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"mode\":\""
                + MainActivity.jsonSafe(getBootVoiceMode()) + "\"}");
    }

    public HttpServer.ApiResponse bootVoiceSet(Map<String, String> query) {
        String mode = ApiValidator.requireBootVoiceMode(query);
        prefs().edit().putString(PREF_BOOT_VOICE_MODE, mode).apply();
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"mode\":\""
                + MainActivity.jsonSafe(mode) + "\"}");
    }
}


