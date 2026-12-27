package com.open.alpha2;

import java.util.Arrays;
import java.util.Map;

/**
 * 輕量 OpenAPI 驅動的參數校驗層 (1+2 方案的第1層)。
 *
 * 對應 {@code openapi/open-alpha2-openapi.yml} 的 parameters / schema 定義，
 * 將舊 {@code MainActivity.require / queryOrDefault / Integer.parseInt / enum 檢查}
 * 這些散在各 handle*Api case 的重複 boilerplate 集中到一處。
 *
 * 設計原則：
 *  - 零額外依賴 (只用 Map/String)，符合此專案 "Android framework + JDK only" 政策 (見 HttpServer.java:34)。
 *  - API 22 相容 (不用 Map.getOrDefault)。
 *  - 拋 IllegalArgumentException，交由 handleApi 外層 catch 統一轉成 {"ok":false,"error":...} (沿用現有 require 的行為)。
 *  -  不做重量級 JSON Schema 校驗，僅做本專案實際需要的：必填、整數、整數範圍、枚舉、boolean。
 *
 * 用法示例 (替換前 vs 後)：
 *   // 舊:
 *   byte id = Byte.parseByte(require(query,"id"));
 *   int angle = Integer.parseInt(require(query,"angle"));
 *   // 新:
 *   int id = ApiValidator.requireIntRange(query,"id",1,20);
 *   int angle = ApiValidator.requireInt(query,"angle");
 *
 *   // 舊:
 *   String preset = queryOrDefault(query,"preset","long");
 *   switch(preset){ case "flash": ... default: ...}
 *   if(!Arrays.asList("long","flash","breathe"...).contains(preset)) error
 *   // 新:
 *   String preset = ApiValidator.optionalEnum(query,"preset",new String[]{"long","flash","breathe","chase","dual","stop"},"long");
 */
public final class ApiValidator {
    private ApiValidator() {}

    /** servo 範圍單一來源（與 openapi spec／MCP schema／McpToolsGenerated 約束一致）：
     *  id 1-22、angle 0-255、time 20-32767ms。之前 UbxApi／ApiDispatcher／
     *  XiaozhiBridge 各寫裸 literal，改漏一處即前後端驗證不一致，收斂到這裡。 */
    public static final int SERVO_ID_MIN = 1;
    public static final int SERVO_ID_MAX = 22;
    /** 全機舵機粒數（servo/all CSV 長度、loop 上限）。 */
    public static final int SERVO_COUNT = 22;
    /** 舊 20 軸 CSV 長度（servo/all 向後兼容：20＝只動 1-20，22＝全動）。 */
    public static final int SERVO_COUNT_LEGACY = 20;
    public static final int SERVO_ANGLE_MIN = 0;
    public static final int SERVO_ANGLE_MAX = 255;
    public static final int SERVO_TIME_MIN_MS = 20;
    public static final int SERVO_TIME_MAX_MS = 32767;
    /** trim/offset 與 servo/one、前端 tuner 一致的安全範圍。 */
    public static final int SERVO_TRIM_MIN = -1000;
    public static final int SERVO_TRIM_MAX = 1000;

    /** 每軸行程＋原點（與 app-core.js SERVO_CALIBRATION 一字不差，實機量度；
     *  改一邊記得改另一邊——servo tab slider 與手柄 jog 共用同一套，
     *  哪個都不可以將舵機頂過機械限位）。
     *  index 0＝1 號舵機；未知軸回 0-255 wire 範圍（fail-safe）。 */
    private static final int[] SERVO_CAL_MIN = {
            5, 50, 55, 5, 30, 55, 100, 20, 35, 35,
            100, 40, 20, 10, 25, 50, 95, 95, 75, 105,
            5, 5};
    private static final int[] SERVO_CAL_MAX = {
            235, 210, 185, 235, 190, 185, 200, 220, 230, 215,
            190, 140, 220, 205, 205, 140, 125, 125, 165, 155,
            235, 235};
    private static final int[] SERVO_CAL_HOME = {
            120, 120, 120, 120, 120, 120, 120, 65, 145, 140,
            120, 120, 175, 95, 100, 120, 120, 120, 120, 120,
            120, 120};

    public static int servoCalMin(int id) {
        if (id < SERVO_ID_MIN || id > SERVO_ID_MAX) return SERVO_ANGLE_MIN;
        return SERVO_CAL_MIN[id - 1];
    }

    public static int servoCalMax(int id) {
        if (id < SERVO_ID_MIN || id > SERVO_ID_MAX) return SERVO_ANGLE_MAX;
        return SERVO_CAL_MAX[id - 1];
    }

    public static int servoCalHome(int id) {
        if (id < SERVO_ID_MIN || id > SERVO_ID_MAX) return 128;
        return SERVO_CAL_HOME[id - 1];
    }

    /** 校準 clamp（未知軸回 0-255 wire clamp；與 app-core.js clampServoAngle 一致）。 */
    public static int clampServoAngle(int id, int value) {
        int lo = servoCalMin(id);
        int hi = servoCalMax(id);
        if (value < lo) return lo;
        if (value > hi) return hi;
        return value;
    }

    /** LED 範圍單一來源（與 openapi spec／MCP schema／McpToolsGenerated 約束一致）：
     *  color 1-7、brightness 1-9、mouth speed 100-1000ms。之前 HTTP（requireColor
     *  等）與 MCP（LedCenter mcpLedSet*）各寫裸 literal／直情不驗，MCP 超範圍
     *  靜默落 JNI——收斂到這裡，兩邊同一套。
     *  注意：TTS／disco 內部直調 breathing(0)（最快）不經這裡驗——0 只是
     *  內部保留值，公開 API（HTTP／MCP／UI slider）一律 100-1000。 */
    public static final int LED_COLOR_MIN = 1;
    public static final int LED_COLOR_MAX = 7;
    public static final int LED_BRIGHTNESS_MIN = 1;
    public static final int LED_BRIGHTNESS_MAX = 9;
    public static final int LED_MOUTH_SPEED_MIN_MS = 100;

    public static final int LED_MOUTH_SPEED_MAX_MS = 1000;
    // ── 內部共用解析（全部 trim；訊息形狀不變）─────────────────────
    private static int parseIntOrThrow(String key, String v) {
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("parameter '" + key + "' must be an integer, got: " + v);
        }
    }

    private static long parseLongOrThrow(String key, String v) {
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("parameter '" + key + "' must be an integer, got: " + v);
        }
    }

    private static int rangeCheck(String key, int v, int min, int max) {
        if (v < min || v > max) {
            throw new IllegalArgumentException("parameter '" + key + "' must be between " + min + " and " + max + ", got: " + v);
        }
        return v;
    }

    private static float parseFloatOrThrow(String key, String v) {
        try {
            float f = Float.parseFloat(v.trim());
            // "NaN" 解析成功但與任何 min/max 比較都 false，會穿過範圍檢查；Infinity 亦不是合法輸入
            if (Float.isNaN(f) || Float.isInfinite(f)) throw new NumberFormatException(v);
            return f;
        } catch (Exception e) {
            throw new IllegalArgumentException("parameter '" + key + "' must be a number, got: " + v);
        }
    }

    private static double parseDoubleOrThrow(String key, String v) {
        try {
            double f = Double.parseDouble(v.trim());
            // "NaN" 解析成功但與任何 min/max 比較都 false，會穿過範圍檢查；Infinity 亦不是合法輸入
            if (Double.isNaN(f) || Double.isInfinite(f)) throw new NumberFormatException(v);
            return f;
        } catch (Exception e) {
            throw new IllegalArgumentException("parameter '" + key + "' must be a number, got: " + v);
        }
    }

    private static Boolean parseBoolOrNull(String key, String v) {
        if ("true".equalsIgnoreCase(v) || "1".equals(v)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(v) || "0".equals(v)) return Boolean.FALSE;
        throw new IllegalArgumentException("parameter '" + key + "' must be true/false, got: " + v);
    }

    private static String checkEnumOrThrow(String key, String v, String[] allowed) {
        for (String a : allowed) if (a.equals(v)) return v;
        throw new IllegalArgumentException("parameter '" + key + "' must be one of " + Arrays.toString(allowed) + ", got: " + v);
    }

    // ── 基礎 ────────────────────────────────────────────────────────
    public static String require(Map<String, String> q, String key) {
        String v = q.get(key);
        if (v == null || v.isEmpty()) {
            throw new IllegalArgumentException("missing required parameter: " + key);
        }
        return v;
    }

    public static String optional(Map<String, String> q, String key, String defaultValue) {
        String v = q.get(key);
        return (v != null && !v.isEmpty()) ? v : defaultValue;
    }

    // ── 整數 ────────────────────────────────────────────────────────
    // 全部 trim（URL 傳 " 90 " 不應該 400）。
    public static int requireInt(Map<String, String> q, String key) {
        return parseIntOrThrow(key, require(q, key));
    }

    public static int optionalInt(Map<String, String> q, String key, int defaultValue) {
        String v = q.get(key);
        if (v == null || v.isEmpty()) return defaultValue;
        return parseIntOrThrow(key, v);
    }

    public static int requireIntRange(Map<String, String> q, String key, int min, int max) {
        return rangeCheck(key, requireInt(q, key), min, max);
    }

    /** 可選整數三態（缺席/空字串回 null；有值超限即 400；camera w/h 配對用）。 */
    public static Integer optionalIntegerRange(Map<String, String> q, String key, int min, int max) {
        String v = q.get(key);
        if (v == null || v.isEmpty()) return null;
        return Integer.valueOf(rangeCheck(key, parseIntOrThrow(key, v), min, max));
    }

    public static int optionalIntRange(Map<String, String> q, String key, int min, int max, int defaultValue) {
        String v = q.get(key);
        if (v == null || v.isEmpty()) return defaultValue;
        return rangeCheck(key, parseIntOrThrow(key, v), min, max);
    }

    /** 浮點參數的範圍驗證。min/max 用 double：浮點範圍通常是小數（比例、增益、門檻），
     *  不是整數。 */
    public static float optionalFloatRange(Map<String, String> q, String key,
                                           double min, double max, float defaultValue) {
        String v = q.get(key);
        if (v == null || v.isEmpty()) return defaultValue;
        float f = parseFloatOrThrow(key, v);
        if (f < min || f > max) {
            throw new IllegalArgumentException("parameter '" + key + "' must be between "
                    + min + " and " + max + ", got: " + f);
        }
        return f;
    }

    /** TTS 音高／語速範圍 (speech/tts、speech/tts_prosody/set 的 pitch／rate；1.0＝正常)。 */
    public static final float TTS_PROSODY_MIN = 0.5f;
    public static final float TTS_PROSODY_MAX = 2.0f;

    /** speech/tts、speech/tts_prosody/set 的 pitch／rate：可選，null＝無帶。
     *  範圍 TTS_PROSODY_MIN..MAX，NaN／Infinity 一律拒收。 */
    public static Float optionalTtsProsody(Map<String, String> q, String key) {
        String v = q.get(key);
        if (v == null || v.isEmpty()) return null;
        float f = parseFloatOrThrow(key, v);
        if (Float.isNaN(f) || f < TTS_PROSODY_MIN || f > TTS_PROSODY_MAX) {
            throw new IllegalArgumentException("parameter '" + key + "' must be between "
                    + TTS_PROSODY_MIN + " and " + TTS_PROSODY_MAX + ", got: " + v);
        }
        return f;
    }

    public static long requireLong(Map<String, String> q, String key) {        return parseLongOrThrow(key, require(q, key));
    }

    public static long optionalLong(Map<String, String> q, String key, long defaultValue) {
        String v = q.get(key);
        if (v == null || v.isEmpty()) return defaultValue;
        return parseLongOrThrow(key, v);
    }

    // ── 浮點 (vosk/endpointer t_*, ubx/speed value) ──────────────────
    public static float requireFloat(Map<String, String> q, String key) {
        return parseFloatOrThrow(key, require(q, key));
    }

    public static float optionalFloat(Map<String, String> q, String key, float defaultValue) {
        String v = q.get(key);
        if (v == null || v.isEmpty()) return defaultValue;
        return parseFloatOrThrow(key, v);
    }

    public static double requireDouble(Map<String, String> q, String key) {
        return parseDoubleOrThrow(key, require(q, key));
    }

    public static double optionalDouble(Map<String, String> q, String key, double defaultValue) {
        String v = q.get(key);
        if (v == null || v.isEmpty()) return defaultValue;
        return parseDoubleOrThrow(key, v);
    }

    // ── Nullable (缺席/空字串回 null, 有值則嚴格解析, 非法拋錯) ──────
    // 用於「兩個可選參數要一起給先有效」(camera w/h) 與「有參數=設定, 無=查詢」
    // (例如 speech/cur_tts_follow_vosk 的 on) 這類三態邏輯, 取代 query.get() + 手動判空。
    public static Integer optionalInteger(Map<String, String> q, String key) {
        String v = q.get(key);
        if (v == null || v.isEmpty()) return null;
        return Integer.valueOf(parseIntOrThrow(key, v));
    }

    public static Boolean optionalBooleanObject(Map<String, String> q, String key) {
        String v = q.get(key);
        if (v == null || v.isEmpty()) return null;
        return parseBoolOrNull(key, v.trim());
    }

    public static String optionalNullable(Map<String, String> q, String key) {
        String v = q.get(key);
        return (v != null && !v.isEmpty()) ? v : null;
    }

    // ── 枚舉 ────────────────────────────────────────────────────────
    public static String requireEnum(Map<String, String> q, String key, String[] allowed) {
        return checkEnumOrThrow(key, require(q, key), allowed);
    }

    public static String optionalEnum(Map<String, String> q, String key, String[] allowed, String defaultValue) {
        String v = q.get(key);
        if (v == null || v.isEmpty()) return defaultValue;
        return checkEnumOrThrow(key, v, allowed);
    }

    public static String optionalEnumNullable(Map<String, String> q, String key, String[] allowed) {
        String v = q.get(key);
        if (v == null || v.isEmpty()) return null;
        return checkEnumOrThrow(key, v, allowed);
    }

    // ── 布林值 ────────────────────────────────────────────────────
    public static boolean requireBoolean(Map<String, String> q, String key) {
        return parseBoolOrNull(key, require(q, key).trim()).booleanValue();
    }

    public static boolean optionalBoolean(Map<String, String> q, String key, boolean defaultValue) {
        String v = q.get(key);
        if (v == null || v.isEmpty()) return defaultValue;
        return parseBoolOrNull(key, v.trim()).booleanValue();
    }

    // ── 常用組合 (對應 openapi 的具體 constraints) ─────────────────
    public static int requireColor(Map<String, String> q) {
        return requireIntRange(q, "color", 1, 7);
    }

    public static int requireBrightness(Map<String, String> q) {
        return requireIntRange(q, "brightness", 1, 9);
    }

    public static String requireLedHeadPreset(Map<String, String> q) {
        return optionalEnum(q, "preset", new String[]{"long","flash","breathe","chase","dual","stop"}, "long");
    }

    public static String requireLedEyePreset(Map<String, String> q) {
        return optionalEnum(q, "preset", new String[]{"long","flash","chase","dual","stop"}, "long");
    }

    public static String requireMouthPreset(Map<String, String> q) {
        return optionalEnum(q, "preset", new String[]{"breathing","off"}, "breathing");
    }

    public static int requireMouthSpeed(Map<String, String> q) {
        return optionalIntRange(q, "speed", 100, 1000, 150);
    }

    /** nuance/iflytek 已死 (機身無 alpha2services,
     *  RobotStub.speech_startTTS 恆回 NOT_INIT)，這個 list 已經收窄到僅 "android" -
     *  傳舊值會直接 invalid-parameter（見下面 test）。之前試過留在 list 誠實回
     *  NOT_INIT，後來決定收窄：死引擎不應該再出現在合法參數裡面
     *  (ApiValidatorTest 有覆蓋拒收)。 */
    /** TTS 引擎：只准 android（機身無 alpha2services，binder 已死）。 */
    public static String requireSpeechEngine(Map<String, String> q) {
        return optionalEnum(q, "engine", new String[]{"android"}, "android");
    }

    public static String optionalRingtoneType(Map<String, String> q) {
        return optionalEnum(q, "type", new String[]{"ringtone","notification"}, "ringtone");
    }

    public static String optionalSerialPort(Map<String, String> q) {
        return optionalEnum(q, "port", new String[]{"head","chest"}, "head");
    }

    public static String optionalUiLang(Map<String, String> q) {
        return optionalEnum(q, "ui_lang", new String[]{"zh","en"}, "zh");
    }

    public static String requireDebugLedFunc(Map<String, String> q) {
        return requireEnum(q, "func", new String[]{"off","on","eye","head"});
    }

    public static String requireWifiLedColor(Map<String, String> q) {
        return requireEnum(q, "color", new String[]{"red","blue","off"});
    }

    public static String requirePadKey(Map<String, String> q) {
        return requireEnum(q, "key", new String[]{"minus","plus"});
    }

    public static String requireXiaozhiTtsEngine(Map<String, String> q) {
        return requireEnum(q, "engine", new String[]{"xiaozhi","android"});
    }

    /** 開機語音模式三選一（見 XiaozhiConfig boot_voice/get|set，實驗 tab 卡）。 */
    public static String requireBootVoiceMode(Map<String, String> q) {
        return requireEnum(q, "mode", new String[]{"off","xiaozhi","vosk"});
    }

    /** ubx/speed value: 0.5–2.0 倍 (見 openapi minimum/maximum + UbxPlayer.setSpeed)。 */
    public static float requireUbxSpeed(Map<String, String> q) {
        return parseUbxSpeedValue(require(q, "value"));
    }

    /** 共用字串版 (供 ubxSpeedResponse 這類已抽出 query 的 helper覆用, 同一套範圍)。 */
    public static float parseUbxSpeedValue(String v) {
        if (v == null || v.isEmpty()) {
            throw new IllegalArgumentException("missing required parameter: value");
        }
        float f;
        try {
            f = Float.parseFloat(v.trim());
        } catch (Exception e) {
            throw new IllegalArgumentException("parameter 'value' must be between 0.5 and 2.0, got: " + v);
        }
        if (Float.isNaN(f) || f < 0.5f || f > 2.0f) {
            throw new IllegalArgumentException("parameter 'value' must be between 0.5 and 2.0, got: " + v);
        }
        return f;
    }

    /** 實驗 tab 面板 token：8–64 字元 URL-safe（英數/-/_，見 PanelAuth）。 */
    public static void checkPanelTokenFormat(String token) {
        if (token == null) {
            throw new IllegalArgumentException("missing required parameter: token/panel_token");
        }
        String v = token.trim();
        if (v.length() < 8 || v.length() > 64 || !v.matches("[A-Za-z0-9\\-_]+")) {
            throw new IllegalArgumentException("token must be 8-64 chars of A-Za-z0-9/-/_");
        }
    }

    /** misc/set_uuid value: 1-31 ASCII 字元 (見 openapi minLength/maxLength)。 */
    public static String requireUuidValue(Map<String, String> q) {
        String v = require(q, "value");
        if (v.length() < 1 || v.length() > 31) {
            throw new IllegalArgumentException("parameter 'value' must be 1-31 ascii chars, got length: " + v.length());
        }
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                throw new IllegalArgumentException("parameter 'value' must be 1-31 ascii chars, got non-ascii at index " + i);
            }
        }
        return v;
    }

    public static int requireVolumePercent(Map<String, String> q) {
        return requireIntRange(q, "percent", 0, 100);
    }

    public static int requireVolumePercent(Map<String, String> q, String key) {
        return requireIntRange(q, key, 0, 100);
    }

    public static int[] requireAngles20(Map<String, String> q) {
        String csv = require(q, "angles");
        String[] parts = csv.split(",");
        // 向後兼容：20（只動 1-20）或 22（全動）都收；其它長度即 400。
        if (parts.length != SERVO_COUNT && parts.length != SERVO_COUNT_LEGACY) {
            throw new IllegalArgumentException("parameter 'angles' must have exactly " + SERVO_COUNT_LEGACY + " or " + SERVO_COUNT + " comma-separated values, got " + parts.length);
        }
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            // 逐顆 0-255（與 spec/MCP schema；與 servo/one 一致，防靜默截 byte wrap 落舵機）。
            int v;
            try {
                v = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("parameter 'angles' element " + (i+1) + " must be integer, got: " + parts[i]);
            }
            if (v < SERVO_ANGLE_MIN || v > SERVO_ANGLE_MAX) {
                throw new IllegalArgumentException("parameter 'angles' element " + (i+1) + " must be between 0 and 255, got: " + v);
            }
            out[i] = v;
        }
        return out;
    }

    /**
     * 校準用 trim CSV：20 或 22 個 comma-separated 值，空字串／"-"／"null"
     * 代表該軸跳過（未掃描／無回授）。回傳長度與輸入一致，未提供 'trims'
     * 時回 null（由 caller 決定是否 required）。
     */
    public static Integer[] optionalTrims20or22(Map<String, String> q) {
        String csv = q.get("trims");
        if (csv == null) return null;
        // -1 保留尾隨空欄，22 軸最後一格留空都算數。
        String[] parts = csv.split(",", -1);
        if (parts.length != SERVO_COUNT && parts.length != SERVO_COUNT_LEGACY) {
            throw new IllegalArgumentException("parameter 'trims' must have exactly "
                    + SERVO_COUNT_LEGACY + " or " + SERVO_COUNT
                    + " comma-separated values, got " + parts.length);
        }
        Integer[] out = new Integer[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String s = parts[i].trim();
            if (s.isEmpty() || "-".equals(s) || "null".equalsIgnoreCase(s)) continue;
            int v;
            try {
                v = Integer.parseInt(s);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("parameter 'trims' element " + (i + 1)
                        + " must be integer or empty, got: " + parts[i]);
            }
            if (v < SERVO_TRIM_MIN || v > SERVO_TRIM_MAX) {
                throw new IllegalArgumentException("parameter 'trims' element " + (i + 1)
                        + " must be between " + SERVO_TRIM_MIN + " and " + SERVO_TRIM_MAX
                        + ", got: " + v);
            }
            out[i] = Integer.valueOf(v);
        }
        return out;
    }

    // ── 回應 helpers (統一 {"ok":...} 形狀) ────────────────────────
    public static HttpServer.ApiResponse ok(String jsonBody) {
        return HttpServer.ApiResponse.ok(jsonBody);
    }

    public static HttpServer.ApiResponse okTrue() {
        return HttpServer.ApiResponse.okTrue();
    }

    public static HttpServer.ApiResponse error(String msg) {
        return HttpServer.ApiResponse.error(msg);
    }
}

