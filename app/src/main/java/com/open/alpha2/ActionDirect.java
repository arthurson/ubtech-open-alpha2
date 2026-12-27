package com.open.alpha2;

import android.content.Context;
import android.util.Log;

import com.ubtechinc.alpha.hardware.HardwareDirectManager;
import com.ubtechinc.alpha.hardware.ubx.UbxFile;
import com.ubtechinc.alpha.hardware.ubx.UbxParser;
import com.ubtechinc.alpha.hardware.ubx.UbxPlayer;

import java.util.ArrayList;
import java.util.List;

/**
 * 內建動作直驅：actionInfo.txt + UbxPlayer。
 */
public final class ActionDirect {
    private static final String TAG = "ActionDirect";

    /** 一鍵全停之後補播的「蹲下站起」回位動作。 */
    public static final String STOP_RECOVERY_ACTION_ID = "1510818174706";

    /** 官方 Alpha2Services v1.1.7.3 `robotStandup()` 20 軸站姿（raw 0-255；
     *  官方 smali 是 signed byte：-51→205、-111→145、-121→135、-79→177。
     *  #19 官方原文是 -6→250，這裡跟 app 安全範圍改為 120。
     *  與 {@link IkPose#BOOT_POSE}／web app-ik.js {@code IK_BOOT_POSE} 一致，改要三哪一起改。 */
    private static final int[] OFFICIAL_BOOT_STANDUP_POSE = {
            120, 205, 120, 120, 35, 120, 120, 63, 145, 135,
            120, 120, 177, 95, 105, 120, 120, 120, 120, 120
    };
    /** 官方 STANDUP_TOTAL_TIME（robotStandup 的 move 時間）。 */
    private static final int OFFICIAL_BOOT_STANDUP_TIME_MS = 2000;

    // actionInfo.txt 行格式（GBK 編碼）：<fileId>##<nameCn>##<nameEn>##<type>，
    // 與舊 AIDL getActionList 行顺序不與（彼為 id/type/nameCn/nameEn），此處重排，
    // 前端收到的 JSON 形狀與以前完全一致，app-actions.js 無需改動。
    private static final String ACTION_DIR = "/sdcard/actions";
    private static final String ACTION_INFO = "/sdcard/actions/actionInfo.txt";

    private final Context appContext;
    private final UbxPlayer ubxPlayer;

    private List<String[]> actionInfoCache; // 每项 [fileId, nameCn, nameEn, type]
    /** assets/web/xiaozhi_actions.json 的解析快取（203 個動作，含 id/nameCn/nameEn）──
     *  於首次使用時才延遲載入，而非在 onCreate() 載入，因為
     *  只有在實際請求小智分頁的 play_action 工具結構時才會用到。
     *  首次載入嘗試前為 null；空（但非 null）的清單表示載入
     *  已嘗試但失敗，或沒有產生任何內容。 */
    private volatile java.util.List<org.json.JSONObject> xiaozhiActionsCache;
    private volatile java.io.File lastPlayedFile;

    public ActionDirect(Context context, UbxPlayer ubxPlayer) {
        this.appContext = context.getApplicationContext();
        this.ubxPlayer = ubxPlayer;
    }

    /** 最後一次正在播/播過的檔 (ubx/speed 正在播重播用；可 null)。 */
    public java.io.File getLastPlayedFile() {
        return lastPlayedFile;
    }

    public void setLastPlayedFile(java.io.File f) {
        lastPlayedFile = f;
    }

    /** 清 actionInfo.txt 緩存（動作包替換後調用，下次 list 即讀新檔）。 */
    public synchronized void invalidateCache() {
        actionInfoCache = null;
    }

    private synchronized List<String[]> loadActionInfo() {
        if (actionInfoCache != null) return actionInfoCache;
        List<String[]> out = new ArrayList<>();
        try {
            java.io.File f = new java.io.File(ACTION_INFO);
            // 先驗大小（不存在/空/超過 1MB 直接當空表）。
            long flen = f.length();
            if (!f.isFile() || flen <= 0 || flen > 1024L * 1024L) {
                Log.w(TAG, "loadActionInfo skip unusual file len=" + flen);
                actionInfoCache = out;
                return out;
            }
            byte[] data = new byte[(int) flen];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try {
                int off = 0;
                while (off < data.length) {
                    int n = in.read(data, off, data.length - off);
                    if (n < 0) break;
                    off += n;
                }
                // 用實際讀到的 bytes（短讀會有 NUL 混入；UTF-8 strict 不得先 fallback GBK）。
                String text = decodeActionInfo(data, off);
                for (String line : text.split("\n")) {
                line = line.trim();
                if (line.isEmpty()) continue;
                String[] cols = line.split("##", -1);
                if (cols.length < 4) continue;
                out.add(new String[]{cols[0].trim(), cols[1].trim(), cols[2].trim(), cols[3].trim()});
                }
            } finally {
                try { in.close(); } catch (Exception ignore) {}
            }
        } catch (Exception e) {
            Log.w(TAG, "loadActionInfo failed", e);
        }
        actionInfoCache = out;
        return out;
    }

    /** actionInfo.txt 解碼：UTF-8 strict 得就用它，不得（GBK 中文）先 fallback
     *  GBK。new String(bytes,"UTF-8") 從來不掟錯（爛 byte 變 U+FFFD），所以要用
     *  REPORT 的 CharsetDecoder 先分得出。 */
    private static String decodeActionInfo(byte[] data, int len) throws Exception {
        try {
            java.nio.charset.CharsetDecoder dec = java.nio.charset.Charset.forName("UTF-8").newDecoder();
            dec.onMalformedInput(java.nio.charset.CodingErrorAction.REPORT);
            dec.onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            return dec.decode(java.nio.ByteBuffer.wrap(data, 0, len)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            return new String(data, 0, len, "GBK");
        }
    }

    /** 讀 assets/web/xiaozhi_actions.json 做 catalog (MCP fuzzy、隨機池共用)。 */
    public java.util.List<org.json.JSONObject> loadXiaozhiActions() {
        java.util.List<org.json.JSONObject> cached = xiaozhiActionsCache;
        if (cached != null) return cached;
        java.util.List<org.json.JSONObject> result = new java.util.ArrayList<>();
        try (java.io.InputStream in = appContext.getAssets().open("web/xiaozhi_actions.json")) {
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] tmp = new byte[4096];
            int n;
            while ((n = in.read(tmp)) != -1) buf.write(tmp, 0, n);
            org.json.JSONArray arr = new org.json.JSONArray(buf.toString("UTF-8"));
            for (int i = 0; i < arr.length(); i++) {
                result.add(arr.getJSONObject(i));
            }
        } catch (Exception e) {
            Log.w(TAG, "loadXiaozhiActions: failed to load assets/web/xiaozhi_actions.json: " + e);
        }
        xiaozhiActionsCache = result;
        return result;
    }

    /** 從「隨機短／隨機長／ACT*」動作群組中隨機挑選一個 id，
     *  再加上下方的頭部手勢額外項目——這些是
     *  robot's own pre-recorded filler-movement actions (隨機組 30 entries:
     *  隨機長1-10、隨機短1-10 各 2 組 id，同一名稱有重複，
     *  例如兩個「隨機短2」條目——兩者皆有效，重複納入
     *  池中也無妨；ACT 家族 26 個條目：ACT0-9 基本小動作＋ACT2-1～
     *  ACT13-3），正是為了「播放些動作讓它看起來有生氣」這個用途，
     *  而非回應任何特定情緒／內容。群組依
     *  nameCn 前綴比對而非寫死 id 清單，這樣即使
     *  xiaozhi_actions.json 重新產生而 id 不同，也能繼續運作；手勢額外項目
     *  為明確指定的 id（使用者已驗證為靜音）。
     *
     *  兩類不入池 (見下面兩個表)：
     *  - 有聲效動作：播的時候韌體會自己出 MP3/音效 (與 TTS 打架，亦不適合 fallback
     *    亂答的時候突然響)。repo 與機身檔都無標記哪個有聲，靠實機人耳驗，
     *    有新發現加 id 入 SOUND_ACTION_IDS 即可。
     *  - Neuron 起身動作 (BackStand/FrontStand)：未經機身實測，驚它睡在這裡
     *    突然起身撞到東西；本身不在隨機組，這裡硬剔純粹防將來 JSON 再生的時候
     *    入錯池。
     *  若該群組因任何原因為空則回傳 null（絕不拋出例外）——
     *  呼叫端必須將其視為正常的「無可播放內容」情況，而非錯誤。 */
    public String resolveRandomActionId() {
        return pickRandomAction(false);
    }

    /** 傾偈手勢：只揀「隨機短」，一樣排除有聲同起身動作。 */
    public String resolveTalkGestureId() {
        return pickRandomAction(true);
    }

    private String pickRandomAction(boolean shortOnly) {
        java.util.List<org.json.JSONObject> actions = loadXiaozhiActions();
        java.util.List<String> pool = new java.util.ArrayList<>();
        for (org.json.JSONObject a : actions) {
            String id = a.optString("id");
            String cn = a.optString("nameCn");
            boolean inRandomGroup = cn.startsWith("隨機短") || cn.startsWith("隨機長")
                    || cn.startsWith("ACT");
            boolean inBasicExtras = false;
            for (String eid : EXTRA_RANDOM_IDS) {
                if (eid.equals(id)) {
                    inBasicExtras = true;
                    break;
                }
            }
            if (shortOnly ? !cn.startsWith("隨機短") : !inRandomGroup && !inBasicExtras) continue;
            if (isNeuronAction(id, cn)) continue;
            boolean noisy = false;
            for (String sid : SOUND_ACTION_IDS) {
                if (sid.equals(id)) {
                    noisy = true;
                    break;
                }
            }
            if (noisy) continue;
            pool.add(id);
        }
        if (pool.isEmpty()) {
            Log.w(TAG, "resolveRandomActionId: pool empty after exclusions!");
            return null;
        }
        return pool.get(new java.util.Random().nextInt(pool.size()));
    }

    /** 隨機池頭部動作加料：低頭／否定／揮右手／揮左手 (全部已驗證無聲效) -
     *  用戶指定可當 random 用。顯式 id，不靠名 (再生 JSON 改名都不怕)。
     *  ACT0-9 與 ACT2-1～ACT13-3 行上面字頭規則，不必逐個列。 */
    private static final String[] EXTRA_RANDOM_IDS = {
            "1464835936012", "1464835936013", "1464835936017", "1464835936018",
    };

    /** 有聲效動作 id 表：桌面 UBX 目錄（alpha2/UBX/actions）有同名子目錄
     *  （裡面有 mp3）者即播的時候韌體會自己出聲，共 120 個（動作包 actions.zip 內 mp3 子目錄全量，已對過 actionInfo.txt）。
     *  語意管線共用：SemanticCenter 播之前先 resolve 做真實 id 再查這個表，
     *  有聲就整句 TTS 對白不說（免與動作音效搶了叭）；隨機 filler 池本身已驗證
     *  全 silent，不必查但照行同一個判斷無妨。有新動作加落機先對一次 UBX 目錄。 */
    private static final String[] SOUND_ACTION_IDS = {
            "1464835936108",
            "1464835936109",
            "1464835936110",
            "1464835936111",
            "1464835936112",
            "1464835936113",
            "1464835936120",
            "1464835936121",
            "1464835936122",
            "1464835936123",
            "1464835936124",
            "1464835936125",
            "1464835936126",
            "1464835936127",
            "1464835936128",
            "1464835936129",
            "1466392694011",
            "1466392694013",
            "1466392694018",
            "1487230160190",
            "1487233706977",
            "1487234282378",
            "1487234521742",
            "1487234946100",
            "1487235353183",
            "1487236251311",
            "1487236451234",
            "1487236640811",
            "1487404045421",
            "1487404045422",
            "1487404045423",
            "1487404045424",
            "1487404045425",
            "1487404045427",
            "1496217022040",
            "1496218328201",
            "1496218474326",
            "1496218581505",
            "1496222666158",
            "1496223873017",
            "1497596360378",
            "1497601531838",
            "1509000679142",
            "1509000749494",
            "1509000823380",
            "1509000873942",
            "1509000925598",
            "1509000967649",
            "1509001004210",
            "1509001038579",
            "1509001083348",
            "1509001132466",
            "1509001176320",
            "1509001327218",
            "1509001368824",
            "1509001404283",
            "1509001441250",
            "1509001488632",
            "1509001526297",
            "1509001595235",
            "1509001630772",
            "1509004509884",
            "1509004572101",
            "1509004595409",
            "1509004621437",
            "1509004646036",
            "1509004671917",
            "1509004727034",
            "1509004756578",
            "1509004782446",
            "1509004810606",
            "1509004843153",
            "1509004868066",
            "1509004889922",
            "1509006885787",
            "1509006924534",
            "1509006974154",
            "1509007070001",
            "1509007097697",
            "1509007137500",
            "1510818517939",
            "1511247440171",
            "1511247506520",
            "1524572711082",
            "1524572829281",
            "1524573025741",
            "1524573159187",
            "1496222140320",
            "1496222140322",
            "1496222140324",
            "1496222140325",
            "1496222140326",
            "1496222140327",
            "1496222140337",
            "1496222140338",
            "1496222140339",
            "1496222140340",
            "1496222140341",
            "1496222140342",
            "1496222140343",
            "1496222140344",
            "1496222140345",
            "1496222140346",
            "1496222140347",
            "1496222140348",
            "1496222140349",
            "1496222140350",
            "1504072789051",
            "1504072789052",
            "1504072789053",
            "1504072789054",
            "1504072789055",
            "1504072789056",
            "1504072789057",
            "1504072789058",
            "1504072789059",
            "1504072789060",
            "1504072789061",
            "1504072789062",
            "1504072789063",
    };

    /** 查一個真實 action id 播的時候會不會自己出聲（上面 SOUND_ACTION_IDS）。
     *  null/空字串一律當無聲（fail-safe：照說話）。 */
    public static boolean isSoundAction(String id) {
        if (id == null || id.isEmpty()) return false;
        for (String sid : SOUND_ACTION_IDS) {
            if (sid.equals(id)) return true;
        }
        return false;
    }

    /** Neuron 起身動作：id 或者中英文名對得上就是 (Blockly 側叫
     *  「Neuron 站起身動作」，未經機身實測)。 */
    static boolean isNeuronAction(String id, String nameCn) {
        if ("BackStand".equals(id) || "FrontStand".equals(id)) return true;
        return "仰躺站立".equals(nameCn) || "趴著站立".equals(nameCn);
    }

    /** 將人類提供的動作名稱（中文或英文，由小智 LLM 傳給
     * self.robot.play_action）解析為 xiaozhi_actions.json 中實際的裝置端動作
     * id。依序嘗試，第一個符合者勝出：
     * 1. id 完全相符（以防呼叫端確實傳入原始 id——仍然有效）。
     * 2. 與 nameCn 或 nameEn 完全相符（nameEn 不分大小寫）。
     * 3. 任一方向的子字串比對（查詢包含動作名稱，或動作名稱包含查詢）——可應
     *    付 LLM 略微改寫的情況，涵蓋名稱前後多字或少字、但其餘部分完全吻合的
     *    常見情形。
     * 若沒有任何足夠接近的符合項則回傳 null——刻意不在低信心下退而「猜個最佳
     * 答案」，因為在實體硬體上執行錯誤的動作，比回覆 LLM 能夠因應的明確「找
     * 不到」更糟（見整個機制所要防止的「raise_left_hand」錯誤）。 */
    public String resolveActionId(String query) {
        java.util.List<org.json.JSONObject> actions = loadXiaozhiActions();
        if (query == null) return null;
        String q = query.trim();
        if (q.isEmpty()) return null;

        for (org.json.JSONObject a : actions) {
            if (q.equals(a.optString("id"))) return a.optString("id");
        }
        for (org.json.JSONObject a : actions) {
            if (q.equals(a.optString("nameCn"))
                    || q.equalsIgnoreCase(a.optString("nameEn"))) {
                return a.optString("id");
            }
        }
        String qLower = q.toLowerCase(java.util.Locale.US);
        for (org.json.JSONObject a : actions) {
            String cn = a.optString("nameCn");
            String en = a.optString("nameEn").toLowerCase(java.util.Locale.US);
            if ((!cn.isEmpty() && (q.contains(cn) || cn.contains(q)))
                    || (!en.isEmpty() && (qLower.contains(en) || en.contains(qLower)))) {
                return a.optString("id");
            }
        }
        return null;
    }

    /** 動作名/ID 解析：fileId > nameEn > nameCn，另支持與目錄 xxx.ubx。
     *  帶 / 的路徑只准 /sdcard/actions 內 .ubx（canonical 鎖死）。 */
    private java.io.File resolveActionFile(String name) {
        if (name == null) return null;
        String n = name.trim();
        if (n.isEmpty()) return null;
        if (n.indexOf('/') >= 0 || n.indexOf('\\') >= 0 || n.endsWith(".ubx")) {
            java.io.File direct = n.indexOf('/') >= 0 || n.indexOf('\\') >= 0
                    ? new java.io.File(n) : new java.io.File(ACTION_DIR + "/" + n);
            try {
                String target = direct.getCanonicalPath();
                String base = new java.io.File(ACTION_DIR).getCanonicalPath();
                if (!target.equals(base) && target.startsWith(base + java.io.File.separator)
                        && target.toLowerCase(java.util.Locale.US).endsWith(".ubx")
                        && direct.isFile()) {
                    return direct;
                }
            } catch (Exception ignore) {}
            if (n.indexOf('/') >= 0 || n.indexOf('\\') >= 0) return null;
        }
        List<String[]> info = loadActionInfo();
        String id = null;
        for (String[] r : info) {
            if (r[0].equals(n)) { id = r[0]; break; }
        }
        if (id == null) {
            for (String[] r : info) {
                if (r[2].equalsIgnoreCase(n)) { id = r[0]; break; }
            }
        }
        if (id == null) {
            for (String[] r : info) {
                if (r[1].equals(n)) { id = r[0]; break; }
            }
        }
        if (id == null) return null;
        java.io.File f = new java.io.File(ACTION_DIR + "/" + id + ".ubx");
        return f.isFile() ? f : null;
    }

    public HttpServer.ApiResponse actionListDirect() {
        List<String[]> info = loadActionInfo();
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"actions\":[");
        boolean first = true;
        for (String[] r : info) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"id\":\"").append(MainActivity.jsonSafe(r[0])).append("\",")
                    .append("\"type\":\"").append(MainActivity.jsonSafe(r[3])).append("\",")
                    .append("\"nameCn\":\"").append(MainActivity.jsonSafe(r[1])).append("\",")
                    .append("\"nameEn\":\"").append(MainActivity.jsonSafe(r[2])).append("\"}");
        }
        sb.append("]}");
        return HttpServer.ApiResponse.ok(sb.toString());
    }

    /** 動作在不在這裡（跌倒看門狗查 BackStand／FrontStand 用；id／中英文名皆可）。 */
    public boolean hasAction(String nameOrId) {
        return resolveActionFile(nameOrId) != null;
    }

    /** UbxPlayer 有無正在播東西（ColorTrackCenter 行路跟用：正在播行路動作的時候不發頭舵機＋不疊新步）。 */
    public boolean isPlaying() {
        try {
            return ubxPlayer.isPlaying();
        } catch (Throwable t) {
            return false;
        }
    }

    public HttpServer.ApiResponse actionPlayDirect(String name) {        java.io.File f = resolveActionFile(name);
        if (f == null) return HttpServer.ApiResponse.error("unknown action: " + name);
        HardwareDirectManager dm = HardwareDirectManager.get(appContext);
        if (!dm.chest().isAvailable()) return HttpServer.ApiResponse.error("chest not available");
        UbxFile ubx;
        try {
            ubx = UbxParser.parseFile(f);
        } catch (Exception e) {
            return HttpServer.ApiResponse.error("parse failed: " + e.getMessage());
        }
        ubxPlayer.stop(); // 搶佔：播新自動停舊
        if (!ubxPlayer.play(ubx, f.getName(), dm.chest(), f)) {
            return HttpServer.ApiResponse.error("cannot start: " + ubxPlayer.lastError());
        }
        lastPlayedFile = f;
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"code\":\"API_ERROR_SUCCEED\",\"name\":\""
                + MainActivity.jsonSafe(f.getName()) + "\",\"total\":" + ubxPlayer.total() + "}");
    }

    /**
     * 內部共用：pure-direct 播指定動作（fileId/中英文名/xxx.ubx 皆可），搶佔式——
     * 先停當前再播，與原廠 playActionName 打斷語義一致。供手勢總停、MCP tool、
     * 語義動作、随機 filler 共用，HTTP action/play 另有「正在播先報錯」守卫故不經此。
     */
    public UbxErrorCode.API_ERROR_CODE playActionDirect(String nameOrId) {
        java.io.File f = resolveActionFile(nameOrId);
        if (f == null) return UbxErrorCode.API_ERROR_CODE.API_ERROR_FAILED;
        HardwareDirectManager dm = HardwareDirectManager.get(appContext);
        if (!dm.chest().isAvailable()) return UbxErrorCode.API_ERROR_CODE.API_ERROR_FAILED;
        UbxFile ubx;
        try {
            ubx = UbxParser.parseFile(f);
        } catch (Exception e) {
            Log.w(TAG, "playActionDirect parse failed " + f, e);
            return UbxErrorCode.API_ERROR_CODE.API_ERROR_FAILED;
        }
        ubxPlayer.stop();
        if (!ubxPlayer.play(ubx, f.getName(), dm.chest(), f)) {
            Log.w(TAG, "playActionDirect not started: " + ubxPlayer.lastError());
            return UbxErrorCode.API_ERROR_CODE.API_ERROR_FAILED;
        }
        lastPlayedFile = f;
        return UbxErrorCode.API_ERROR_CODE.API_ERROR_SUCCEED;
    }

    /**
     * 官方 v1.1.7.3 開機起身序列（參考 AlphaMainSeviceImpl.initThread）：
     *   1. robotStandup() 固定站姿 20 軸 raw + 2000ms——零檔案依賴，一開機就站。
     *   2. 之後才發官方開機握手：cmd 0x01 START（狀態查詢＋電源初始化，回 0x8A
     *      DC 狀態）＋ cmd 0x35[2] 查「充電時播放」（queryChargePlay 原文）。
     *      （官方次序就是站姿先，ChestStartThread 那兩條是 5s+ 之後才出，
     *      這裡等 2.2s 站姿 move 行完才補，不阻住個 2s move。）
     *
     * 官方 robotStandup 用 cmd 0x34(52)。5-mic 本 repo 真機直驅實測 0x34 有
     * ACK 不動，故 5-mic 用同一 payload 行 cmd 0x03；2-mic 照官方用 cmd 0x34
     *（DirectChestController.setAllServos 內部按 HardwareVersion 分流）。
     *
     * 站姿發不出（串口關了）短重試 3 次；一 send 得出即回 true——官方是
     * fire-and-forget，沒有 ACK 可等，調用方不要當 false 是「MCU 沒有做」。
     */
    public boolean officialBootStandup() {
        HardwareDirectManager dm = HardwareDirectManager.get(appContext);
        if (!dm.chest().isAvailable()) return false;
        boolean sent = false;
        for (int attempt = 0; attempt < 3 && !sent; attempt++) {
            if (dm.chest().setAllServos(OFFICIAL_BOOT_STANDUP_POSE,
                    (short) OFFICIAL_BOOT_STANDUP_TIME_MS)) {
                ubxPlayer.notePose(OFFICIAL_BOOT_STANDUP_POSE);
                sent = true;
                break;
            }
            Log.w(TAG, "official boot standup send failed, retry " + (attempt + 1) + "/3");
            try {
                Thread.sleep(500);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        if (!sent) return false;
        // 等 2s 站姿 move 行完才發官方開機握手（與官方一樣是之後才出）。
        try {
            Thread.sleep(OFFICIAL_BOOT_STANDUP_TIME_MS + 200L);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return true; // 站姿已經發出，握手不發都不改變結果
        }
        dm.chest().sendStart();
        dm.chest().queryChargePlay();
        // START／掃描可能令胸板重播上次動作（例如死機前最後一格 IK）。
        // 再送站姿兩次，確保開機最終停在站姿，不會「自己做回之前既動作」。
        for (int i = 0; i < 2; i++) {
            try {
                Thread.sleep(i == 0 ? 600L : 1200L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return true;
            }
            if (dm.chest().setAllServos(OFFICIAL_BOOT_STANDUP_POSE,
                    (short) OFFICIAL_BOOT_STANDUP_TIME_MS)) {
                ubxPlayer.notePose(OFFICIAL_BOOT_STANDUP_POSE);
            }
        }
        return true;
    }

    /**
     * 只送官方固定站姿（20 軸、2 秒），唔發開機 START／queryChargePlay。
     * 離開省電時 0x40 [0,0] 之後用呢個直接叫機械人企返起身；
     * 唔經 action 播放，所以唔會觸發 PowerControl.exitPowerSaveIfNeeded()。
     */
    public boolean standUp() {
        HardwareDirectManager dm = HardwareDirectManager.get(appContext);
        if (!dm.chest().isAvailable()) return false;
        boolean sent = dm.chest().setAllServos(OFFICIAL_BOOT_STANDUP_POSE,
                (short) OFFICIAL_BOOT_STANDUP_TIME_MS);
        if (sent) ubxPlayer.notePose(OFFICIAL_BOOT_STANDUP_POSE);
        Log.i(TAG, "power-save standUp sent=" + sent);
        return sent;
    }

    /**
     * 內部共用：一鍵全停（動作部分）——截停 UbxPlayer 後补播 STOP_RECOVERY_ACTION_ID
     * 蹲下站起回位。回位播不播到不影響返回值。供 0x5e 手勢（含拍頭雙 pad）、
     * MCP stop_action、HTTP action/stop 共用。
     */
    public UbxErrorCode.API_ERROR_CODE stopActionWithRecovery() {
        ubxPlayer.stop();
        try {
            UbxErrorCode.API_ERROR_CODE rec = playActionDirect(STOP_RECOVERY_ACTION_ID);
            if (rec != UbxErrorCode.API_ERROR_CODE.API_ERROR_SUCCEED) {
                Log.w(TAG, "recovery not started: " + ubxPlayer.lastError());
            }
        } catch (Exception e) {
            Log.w(TAG, "recovery play failed", e);
        }
        return UbxErrorCode.API_ERROR_CODE.API_ERROR_SUCCEED;
    }

    /**
     * 小智影相專用（B 方案：站直再影）——截停＋播回位站直，並等到播完（或超時）
     * 先回，等調用方影那下不動。調用方已在 MCP tool thread（不是 ws read loop），
     * block 幾秒無問題。超時／起不到都照回（快門重要過姿勢），調用方直接影。
     */
    public boolean stopAndRecoverBlocking(long timeoutMs) {
        stopActionWithRecovery();
        long deadline = System.currentTimeMillis() + Math.max(1000, timeoutMs);
        try {
            // 回位動作起播有一點點遲（parse＋起 thread），先等一會兒，不是會誤判已定。
            Thread.sleep(300);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
        while (isPlaying() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        boolean settled = !isPlaying();
        if (!settled) {
            Log.w(TAG, "stopAndRecoverBlocking: still playing after timeout");
        }
        return settled;
    }

    // -- MCP tools (XiaozhiBridge callTool switch 轉調) --

    /** self.robot.list_actions 本體 (XiaozhiBridge 轉調)。純讀, 不碰硬件。 */
    public SonarCenter.McpResult mcpListActions() {
        org.json.JSONArray arr = new org.json.JSONArray();
        for (org.json.JSONObject a : loadXiaozhiActions()) {
            arr.put(a);
        }
        return SonarCenter.McpResult.ok(arr.toString());
    }

    /** self.robot.play_action 本體 (XiaozhiBridge 轉調)。
     *  小智傳過來的是人類語言的動作名 (中文/英文)，這裡做 fuzzy match 找出真正對應機身檔案的 id。 */
    public SonarCenter.McpResult mcpPlayAction(org.json.JSONObject arguments) {
        String actionName = arguments.optString("name", "");
        if (actionName.isEmpty()) {
            return SonarCenter.McpResult.missingArg("name");
        }
        String resolvedId = resolveActionId(actionName);
        if (resolvedId == null) {
            return SonarCenter.McpResult.err("no action found matching \"" + actionName
                    + "\" - call self.robot.list_actions to see valid names");
        }
        UbxErrorCode.API_ERROR_CODE code = playActionDirect(resolvedId);
        return new SonarCenter.McpResult(!MainActivity.isOk(code),
                String.valueOf(code) + " (matched \"" + actionName + "\" -> id " + resolvedId + ")");
    }

    /** self.robot.stop_action 本體 (XiaozhiBridge 轉調)。
     *  pure-direct：一鍵全停+蹲下站起回位，和 HTTP action/stop 與語義。 */
    public SonarCenter.McpResult mcpStopAction() {
        UbxErrorCode.API_ERROR_CODE code = stopActionWithRecovery();
        return new SonarCenter.McpResult(!MainActivity.isOk(code), String.valueOf(code));
    }

    /** self.robot.play_random_action 本體 (XiaozhiBridge 轉調)。 */
    public SonarCenter.McpResult mcpPlayRandomAction() {
        String randomId = resolveRandomActionId();
        if (randomId == null) {
            return SonarCenter.McpResult.err("no random-movement actions available");
        }
        UbxErrorCode.API_ERROR_CODE code = playActionDirect(randomId);
        return new SonarCenter.McpResult(!MainActivity.isOk(code),
                String.valueOf(code) + " (played random action id " + randomId + ")");
    }

}

