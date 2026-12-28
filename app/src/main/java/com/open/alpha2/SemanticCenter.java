package com.open.alpha2;


import android.util.Log;

import java.util.Map;

/**
 * 本地語意配對膠水：對話語言→matcher（未設就文字判斷）＋TTS/動作執行。
 *
 * FUNCTION 真執行（2026-09 起不再得把口）：
 * stopall=跟雙鍵總停（動作+TTS+音樂/電台，不停 mic）；
 * volumeup/down=行一格系統音量（經 AudioCenter，與 +/- pad）；
 * bton/btoff=開關藍牙（經 DeviceStatus）；
 * wifion/wifioff=開關無線網路（經 DeviceStatus）；
 * powersave/poweroff/reboot=經 PowerControl 真執行（胸板 0x40／胸板 0x02＋頭板 0x16／頭板 0x21＋sys.powerctl reboot）；
 * takepicture=高清存檔（經 CameraApi，不報路徑）；
 * musicplay/next/prev=本地音樂首首/上首/下首（經 AudioCenter，檔名排序循環）。
 * 新增 collaborator 經 setter 後補（避開 MainActivity onCreate 建構順序 cycle）。
 */
public final class SemanticCenter {

    private static final String TAG = "SemanticCenter";

    /** TTS 之後要等多久才播動作, 沿用悠聊 RobotActionBusiness.startBusiness() 反編譯
     *  出來的原本時序 (先 TTS, sleep 200ms, 才播動作 - 兩者是分開、非同步的 AIDL
     *  call, 只靠這個 sleep 頂住, 沒有等 TTS 真的播完才動)。用戶已確認沿用悠聊原本
     *  這樣做, 不改成等 TTS 播完才動。 */
    private static final int SEMANTIC_TTS_TO_ACTION_DELAY_MS = 200;

    private final SemanticMatcherZh semanticMatcherZh;
    private final SemanticMatcherEn semanticMatcherEn;
    private final SemanticMatcherEs semanticMatcherEs;
    private final SemanticMatcherFr semanticMatcherFr;
    private final SemanticMatcherJa semanticMatcherJa;
    private final SemanticMatcherDe semanticMatcherDe;
    private final SemanticMatcherIt semanticMatcherIt;
    private final SemanticMatcherPt semanticMatcherPt;
    private final SemanticMatcherKo semanticMatcherKo;
    private final SemanticMatcherRu semanticMatcherRu;
    private final ActionDirect actionDirect;
    private final TtsCenter ttsCenter;

    /** FUNCTION 真執行 collaborator（setter 後補，見上；未補就 null-guard 跳過副作用、照 TTS）。 */
    private volatile AudioCenter audioCenter;
    private volatile DeviceStatus deviceStatus;
    private volatile CameraApi cameraApi;
    private volatile GestureCenter.Host speechStopHost;
    /** 電源 FUNCTION（powersave／poweroff／reboot）經 PowerControl 要 Context；
     *  同其他 collaborator 一樣 setter 後補，未補就回失敗提示、不 crash。 */
    private volatile android.content.Context appContext;
    private volatile LocalLlmController localLlm;

    public void setAudioCenter(AudioCenter c) { audioCenter = c; }
    public void setDeviceStatus(DeviceStatus d) { deviceStatus = d; }
    public void setCameraApi(CameraApi c) { cameraApi = c; }
    public void setSpeechStopHost(GestureCenter.Host h) { speechStopHost = h; }
    /** 本地 LLM（MNN）：模型 ready 時接管對話（未 set／未載入＝照舊離線語意庫）。 */
    public void setLocalLlm(LocalLlmController c) { localLlm = c; }
    public void setAppContext(android.content.Context c) {
        appContext = c != null ? c.getApplicationContext() : null;
    }

    /** 離線對話「隨機動作」開關 prefs key（預設開＝與以前行為一致）。
     *  管邊樣：type=CHAT 的閒聊／聽不明亂答（問法庫裡面 actionId=__RANDOM__ 那批）
     *  答完（TTS 後 200ms）會不會順便做個隨機動作。用戶明講要做的動作
     *  （ACTION 類／分類隨機「跳舞」）與 FUNCTION 類不受影響，照做。
     *  對應小智 tab 的 xiaozhi/filler_action 開關（見 XiaozhiConfig.fillerActionGet）。 */
    private static final String PREF_SEMANTIC_RANDOM_MOVE_ENABLED = "semantic_random_move_enabled";

    /** prefs 後補（SemanticCenter 建構時無 Context，同上面 collaborator 一樣經 setter）。
     *  未補就當預設開。 */
    private volatile android.content.SharedPreferences prefs;

    public void setPrefs(android.content.SharedPreferences p) { prefs = p; }

    public boolean isRandomMoveEnabled() {
        try {
            android.content.SharedPreferences p = prefs;
            return p == null || p.getBoolean(PREF_SEMANTIC_RANDOM_MOVE_ENABLED, true);
        } catch (Throwable e) {
            return true;
        }
    }

    public HttpServer.ApiResponse randomMoveGet() {
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"enabled\":" + isRandomMoveEnabled() + "}");
    }

    public HttpServer.ApiResponse randomMoveSet(Map<String, String> query) {
        boolean enabled = ApiValidator.requireBoolean(query, "enabled");
        android.content.SharedPreferences p = prefs;
        if (p == null) {
            // setPrefs 未補（建構次序問題）：明確報錯，不要回 ok 但沒有寫入。
            return HttpServer.ApiResponse.error("semantic prefs not ready");
        }
        p.edit().putBoolean(PREF_SEMANTIC_RANDOM_MOVE_ENABLED, enabled).apply();
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"enabled\":" + enabled + "}");
    }

    /** 對話語言（zh/en/es/fr/ja/de/it/pt/ko/ru；null＝未設）：vosk/load 換 model 當時經 setDialogueLang()
     *  傳入。vosk 什麼話就對什麼 matcher；十個以外（setDialogueLang 不收，
     *  入不到 dialogueLang）一律行英文兜底（下面 "zh".equals 以外就是這條規則）。 */
    private volatile String dialogueLang;

    /** 對話語言設定（VoskApi 經 vosk/load 換 model 當時傳入；僅收 zh/en/es/fr/ja/de/it/pt/ko/ru）。
     *  TTS 不綁這個——用什麼 TTS 全由使用者決定，這裡僅決定用哪個 matcher，
     *  答案讀什麼 locale 跟主語言（見 handleSemanticMatch）。 */
    public void setDialogueLang(String lang) {
        if ("zh".equals(lang) || "en".equals(lang) || "es".equals(lang) || "fr".equals(lang) || "ja".equals(lang)
                || "de".equals(lang) || "it".equals(lang) || "pt".equals(lang) || "ko".equals(lang) || "ru".equals(lang)) dialogueLang = lang;
    }

    public SemanticCenter(SemanticMatcherZh semanticMatcherZh,
            SemanticMatcherEn semanticMatcherEn, SemanticMatcherEs semanticMatcherEs,
            SemanticMatcherFr semanticMatcherFr, SemanticMatcherJa semanticMatcherJa,
            SemanticMatcherDe semanticMatcherDe, SemanticMatcherIt semanticMatcherIt,
            SemanticMatcherPt semanticMatcherPt, SemanticMatcherKo semanticMatcherKo,
            SemanticMatcherRu semanticMatcherRu,
            ActionDirect actionDirect, TtsCenter ttsCenter) {
        this.semanticMatcherZh = semanticMatcherZh;
        this.semanticMatcherEn = semanticMatcherEn;
        this.semanticMatcherEs = semanticMatcherEs;
        this.semanticMatcherFr = semanticMatcherFr;
        this.semanticMatcherJa = semanticMatcherJa;
        this.semanticMatcherDe = semanticMatcherDe;
        this.semanticMatcherIt = semanticMatcherIt;
        this.semanticMatcherPt = semanticMatcherPt;
        this.semanticMatcherKo = semanticMatcherKo;
        this.semanticMatcherRu = semanticMatcherRu;
        this.actionDirect = actionDirect;
        this.ttsCenter = ttsCenter;
    }

    /** 判斷一句輸入文字是否應該用中文 matcher 處理: 有任何 CJK 統一表意文字 (漢字)
     *  就當中文, 完全沒有就當英文。現在降做後備：僅對話語言未設（開機預設、
     *  從來沒有 set 過）當時用；一設了就跟設定行（見 handleSemanticMatch），
     *  不再單靠文字。中英文夾雜的句子
     *  (例如 "跳個 dance") 會因為有漢字而當中文 - 這是刻意的簡化,
     *  不追求完美的語言偵測, 對這個用途已經夠準確。 */
    private static boolean looksChinese(String text) {
        if (text == null) return false;
        int n = text.length();
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true;
        }
        return false;
    }

    /** 將一句文字 (可能是語音引擎真正辨識到的, 也可能是 speech/semantic_simulate
     *  這個 endpoint 用來測試的打字輸入) 對照 1000 條問法配對, 命中就執行悠聊原本的
     *  「先 TTS、再隔 200ms 播動作」流程。找不到就什麼都不做 (不是錯誤 - 用戶說的話不在
     *  那 1000 條裡面是很正常的事, 悄悄地不回應好過亂回一個不相關的回覆), 回傳 null。
     *
     *  用哪個 matcher：有設對話語言就跟設定（vosk 什麼話就對什麼 matcher；
     *  SemanticMatcherZh/En/Es/Fr/Ja/De/It/Pt/Ko/Ru 結構一致、資料獨立, 不會互相影響），只用主那個，
     *  不試其他語言，不搶走，不兜底。
     *  未設就沿用 looksChinese()（有漢字行中文 semantic_zh.json，
     *  沒有就行英文 semantic_en.json；西文／法文／日文／德文／意大利文／葡萄牙文／韓文／俄文一定要經設定先入到）。
     *
     *  骨架語言（問法庫／fallback 空）match() 回 null：主 matcher 是骨架就全程靜音，
     *  不會用別家 fallback 亂答。
     *
     *  TTS locale 跟主語言（不是跟輸入文字），嘴 LED 與動作流程不變。
     *
     *  回傳 MatchResult (而不是 void) 是為了讓 speech/semantic_simulate 這個 endpoint 用來
     *  即時告訴前端「有沒有配對中」, publishEvent=false 那個用法不會再經由 EventBus
     *  多 publish 一次 (前端 sendSpeechChatText() 已經即時用 HTTP response 顯示)。
     *
     *  TTS/動作執行本身依然在獨立 thread 上做 AIDL blocking call, 不在呼叫者的
     *  thread (可能是 HTTP worker thread) 上直接做 - 和 triggerRandomFillerAction()
     *  一致的安全做法。 */
    public SemanticMatcherZh.MatchResult handleSemanticMatch(final String text,
                                                                         final boolean publishEvent) {
        return handleSemanticMatch(text, publishEvent, false);
    }

    /** @param commandsOnly true＝只執行明確指令；其他回 null（唔做任何嘢），由 LLM 接手。 */
    private SemanticMatcherZh.MatchResult handleSemanticMatch(final String text,
            final boolean publishEvent, final boolean commandsOnly) {
        final boolean textChinese = looksChinese(text);
        // 主語言：有設跟設定（zh/en/es/fr/ja/de/it/pt/ko/ru），未設就沿用 looksChinese（有漢字中文、沒有就英文；
        // 西文／法文／日文／德文／意大利文／葡萄牙文／韓文／俄文一定要經設定先入到）。只用主那個 matcher，
        // 不試其他語言：主不中就用主那個 fallback，不會跨語言搶走／兜底。
        final String lang;
        if (dialogueLang != null) {
            lang = dialogueLang;
        } else {
            lang = textChinese ? "zh" : "en";
        }
        final SemanticMatcherBase mainMatcher = matcherFor(lang);
        final String hitLang = lang;

        SemanticMatcherBase.MatchResult result = mainMatcher != null ? mainMatcher.match(text) : null;
        if (result == null) {
            return null; // 空白輸入／骨架空庫 - 悄悄地不做事, 不算錯誤
        }
        if (commandsOnly && !isCommand(result, hitLang, text)) return null;
        // 裡面條 thread 捉不到 reassigned 過的 result，用 final 影子。
        final SemanticMatcherBase.MatchResult finalResult = result;
        // 主語言：TTS locale＋分類隨機都跟它（final 下來給下面條 thread 用）。
        final String hitLangFinal = hitLang;
        if (publishEvent) {
            EventBus.get().publish("semantic_match",
                    "{\"question\":\"" + MainActivity.jsonSafe(result.question) + "\","
                            + "\"type\":\"" + MainActivity.jsonSafe(result.type) + "\","
                            + "\"operation\":\"" + MainActivity.jsonSafe(result.operation) + "\","
                            + "\"answer\":\"" + MainActivity.jsonSafe(result.answer) + "\","
                            + "\"llm\":" + result.llm + ","
                            + (result.llmStatsJson != null
                                    ? "\"llmStats\":" + result.llmStatsJson + "," : "")
                            + "\"actionId\":\"" + MainActivity.jsonSafe(result.actionId) + "\"}");
        }

        // 機身已無 iFlytek/Nuance (無 alpha2services),
        // robot.speech_startTTS() 只會回 NOT_INIT 全程靜音。語意配對答案改行
        // Android 內置 TTS (與 speech/tts engine=android 分支同一部機), 依答案
        // 語言選 locale。嘴 LED 關燈靠 Android TTS 個 UtteranceProgressListener
        // (見 TtsCenter.initAndroidTts), 不用自動關滅。
        final String ttsAnswer = finalResult.answer;
        // TTS locale 跟主語言（西文／法文／日文／德文／意大利文／葡萄牙文／韓文／俄文答案用對應語言讀，否則口音會好怪）。
        final java.util.Locale ttsLocale;
        if ("ru".equals(hitLangFinal)) {
            ttsLocale = new java.util.Locale("ru");
        } else if ("ko".equals(hitLangFinal)) {
            ttsLocale = new java.util.Locale("ko");
        } else if ("pt".equals(hitLangFinal)) {
            ttsLocale = new java.util.Locale("pt");
        } else if ("it".equals(hitLangFinal)) {
            ttsLocale = new java.util.Locale("it");
        } else if ("de".equals(hitLangFinal)) {
            ttsLocale = new java.util.Locale("de");
        } else if ("ja".equals(hitLangFinal)) {
            ttsLocale = new java.util.Locale("ja");
        } else if ("fr".equals(hitLangFinal)) {
            ttsLocale = new java.util.Locale("fr");
        } else if ("es".equals(hitLangFinal)) {
            ttsLocale = new java.util.Locale("es");
        } else if ("en".equals(hitLangFinal)) {
            ttsLocale = java.util.Locale.ENGLISH;
        } else {
            ttsLocale = java.util.Locale.SIMPLIFIED_CHINESE;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                // FUNCTION 真執行：副作用先行（與 TTS/動作流程與 thread，背景線程安全；
                // camera takePhoto 最長 8s，絕不可搬去主線程）。
                // ttsOverride 非 null 就用它代替 JSON 靜態答案（失敗/動態歌名用，跟命中語言）。
                String ttsOverride = runFunctionSideEffect(finalResult, hitLangFinal);
                // 先 resolve 做真實 action id（分類隨機/__RANDOM__ 本來播那刻先解，
                // 家下播之前就要知有無聲，所以提早解；解不到 null 就當無動作行）。
                String actionId = finalResult.actionId;
                if (actionId != null && actionId.startsWith("__RANDOM_CATEGORY__")) {
                    // 用戶說到分類名 (例如「跳舞」/"Dance for me") 但沒有
                    // 說出具體是哪個動作 - 在 203 動作清單的對應分類 (例如
                    // DANCE_KIDS/YOGA_ANY) 裡面隨機選一個。和下面 "__RANDOM__"
                    // (完全不限分類, 203 個隨便選) 不同, 這是分類限定的隨機。中英文
                    // matcher 共用同一份 action_category_pools.json, 哪個 instance
                    // 呼叫結果都一樣, 直接用主 matcher。
                    final SemanticMatcherBase hitMatcher = mainMatcher;
                    actionId = hitMatcher != null
                            ? hitMatcher.resolveCategoryRandomActionId(actionId) : null;
                } else if ("__RANDOM__".equals(actionId)) {
                    // TFBOY 這類 operation 在原廠問法裡沒有固定動作 - 沿用
                    // triggerRandomFillerAction() 已有的隨機動作池 (203 個動作裡
                    // 「隨機短/長」開頭的那批, 專門用來做這種「動一下讓它生動一點」的效果)。
                    // CHAT 閒聊／聽不明亂答帶的隨機動作受「隨機動作」開關管：
                    // 關了就只是 TTS（actionId=null，下面照說話不動）。
                    // 非 CHAT（例如 ACTION 類個別 __RANDOM__）是用戶明講要做的，不受開關影響。
                    if (RandomMovePolicy.suppress(finalResult.type, isRandomMoveEnabled())) {
                        actionId = null;
                    } else {
                        actionId = actionDirect.resolveRandomActionId();
                    }
                }
                // 有聲動作：成句 TTS 對白不說（免與動作本身的音效搶了叭），
                // 直接播動作就算。注意 simulate response 照回 answer 文字
                //（前端氣泡顯示用），只是不出聲。
                if (actionId != null && ActionDirect.isSoundAction(actionId)) {
                    Log.i(TAG, "sound action " + actionId + ", suppressing TTS answer");
                    actionDirect.playActionDirect(actionId); // pure-direct：舊 AIDL 已無服務承載
                    return;
                }
                String speakText = (ttsOverride != null) ? ttsOverride : ttsAnswer;
                if (speakText != null && !speakText.isEmpty()) {
                    LedCenter.startMouthLedForTts();
                    if (!ttsCenter.speakAndroidTts(speakText, ttsLocale)) {
                        LedCenter.stopMouthLedForTts();
                    }
                }
                if (actionId == null) {
                    return; // resolve 不到動作（隨機池空）或部分 FUNCTION 類沒動作，TTS 完就結束
                }
                try {
                    Thread.sleep(SEMANTIC_TTS_TO_ACTION_DELAY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                actionDirect.playActionDirect(actionId); // pure-direct：舊 AIDL 已無服務承載
            }
        }, "SemanticMatchAction").start();
        return result;
    }

    private SemanticMatcherBase matcherFor(String lang) {
        if ("ru".equals(lang)) return semanticMatcherRu;
        if ("ko".equals(lang)) return semanticMatcherKo;
        if ("pt".equals(lang)) return semanticMatcherPt;
        if ("it".equals(lang)) return semanticMatcherIt;
        if ("de".equals(lang)) return semanticMatcherDe;
        if ("ja".equals(lang)) return semanticMatcherJa;
        if ("fr".equals(lang)) return semanticMatcherFr;
        if ("es".equals(lang)) return semanticMatcherEs;
        if ("en".equals(lang)) return semanticMatcherEn;
        return semanticMatcherZh;
    }

    private static boolean isCommand(SemanticMatcherBase.MatchResult r, String lang, String text) {
        return LlmCommandPolicy.isCommand(r.type, r.operation, r.matched, r.matchLayer, lang,
                normalizeCommand(text), normalizeCommand(r.question));
    }

    private static String normalizeCommand(String s) {
        return s == null ? "" : SemanticMatcherBase.normalizeForMatch(
                SimplifiedToTraditional.toTraditional(s.trim()));
    }

    /** 只配對唔執行：呢句係咪要行離線語意庫嘅指令。 */
    private boolean isCommandText(String text) {
        String lang = dialogueLang != null ? dialogueLang : (looksChinese(text) ? "zh" : "en");
        SemanticMatcherBase matcher = matcherFor(lang);
        SemanticMatcherBase.MatchResult r = matcher != null ? matcher.match(text) : null;
        return r != null && isCommand(r, lang, text);
    }

    /** FUNCTION op 副作用（背景線程調用）。回 null=用 JSON 靜態答案照 TTS；
     *  回非 null=改播這句（失敗提示/動態歌名，跟 lang 命中語言）。
     *  非 FUNCTION 或未知 op 一律回 null。
     *  powersave/poweroff/reboot 經 PowerControl（同面板／API 同一條硬體 handshake）。 */
    private String runFunctionSideEffect(SemanticMatcherBase.MatchResult r, String lang) {
        if (r == null || !"FUNCTION".equals(r.type) || r.operation == null) return null;
        String op = r.operation;
        try {
            if ("volumeup".equals(op)) {
                if (audioCenter != null) audioCenter.adjustSystemVolume(true);
                return null;
            }
            if ("volumedown".equals(op)) {
                if (audioCenter != null) audioCenter.adjustSystemVolume(false);
                return null;
            }
            if ("stopall".equals(op)) {
                // 跟雙鍵總停：先截停各路，再由外層 TTS 播「全部停」答案（不會自宮，
                // 因為 stop 在 speak 之前行）。
                try { actionDirect.stopActionWithRecovery(); } catch (Exception e) {
                    Log.w(TAG, "stopall: stopAction failed", e);
                }
                try {
                    if (speechStopHost != null) speechStopHost.stopAllSpeech();
                    else ttsCenter.stop();
                } catch (Exception e) {
                    Log.w(TAG, "stopall: stopSpeech failed", e);
                }
                try {
                    if (audioCenter != null) {
                        audioCenter.stopLocalMusicPlayback();
                        audioCenter.stopRadioPlayback();
                    }
                } catch (Exception e) {
                    Log.w(TAG, "stopall: stopMusic failed", e);
                }
                return null;
            }
            if ("bton".equals(op) || "btoff".equals(op)) {
                boolean wantOn = "bton".equals(op);
                if (deviceStatus == null) return null;
                boolean ok = deviceStatus.setBluetoothEnabled(wantOn);
                if (ok) return null;
                return functionText(lang, wantOn ? "btOnFail" : "btOffFail", null);
            }
            if ("wifion".equals(op) || "wifioff".equals(op)) {
                boolean wantOn = "wifion".equals(op);
                if (deviceStatus == null) return null;
                boolean ok = deviceStatus.setWifiEnabled(wantOn);
                if (ok) return null;
                return functionText(lang, wantOn ? "wifiOnFail" : "wifiOffFail", null);
            }
            if ("powersave".equals(op) || "poweroff".equals(op) || "reboot".equals(op)) {
                return runPowerFunction(op, lang);
            }
            if ("takepicture".equals(op)) {
                if (cameraApi == null) return functionText(lang, "camNotReady", null);
                try {
                    HttpServer.ApiResponse resp = cameraApi.takePhotoSave(
                            new java.util.HashMap<String, String>());
                    String body = resp != null ? resp.body : "";
                    if (body != null && body.contains("\"ok\":true")) return null; // 成功播 JSON 靜態「已拍好」
                    return functionText(lang, "camFail", null);
                } catch (Exception e) {
                    Log.w(TAG, "takepicture failed", e);
                    return functionText(lang, "camFail", null);
                }
            }
            if ("musicplay".equals(op) || "musicnext".equals(op) || "musicprev".equals(op)) {
                if (audioCenter == null) return functionText(lang, "musicNotReady", null);
                String name;
                if ("musicnext".equals(op)) name = audioCenter.playNextLocalMusic();
                else if ("musicprev".equals(op)) name = audioCenter.playPrevLocalMusic();
                else name = audioCenter.playFirstLocalMusic();
                if (name == null) return functionText(lang, "musicEmpty", null);
                String base = name;
                int dot = base.lastIndexOf('.');
                if (dot > 0) base = base.substring(0, dot);
                return functionText(lang, "musicNow", base);
            }
        } catch (Exception e) {
            Log.w(TAG, "runFunctionSideEffect op=" + op + " failed", e);
        }
        return null;
    }

    /** 電源 FUNCTION：跟面板／API 一樣經 PowerControl（省電胸板 0x40；關機胸板 0x02＋頭板 0x16；
     *  重開機頭板 0x21＋setprop sys.powerctl reboot）。成功回 null（照 JSON 靜態答案），
     *  失敗回對應語言提示。背景線程調用，唔阻 HTTP／UI。 */
    private String runPowerFunction(String op, String lang) {
        final String failKey;
        if ("powersave".equals(op)) {
            failKey = "powerSaveFail";
        } else if ("poweroff".equals(op)) {
            failKey = "powerOffFail";
        } else {
            failKey = "rebootFail";
        }
        android.content.Context ctx = appContext;
        if (ctx == null) return functionText(lang, failKey, null);
        try {
            HttpServer.ApiResponse resp;
            if ("powersave".equals(op)) {
                java.util.Map<String, String> q = new java.util.HashMap<String, String>();
                q.put("on", "true");
                resp = PowerControl.powerSaveResponse(ctx, q);
            } else if ("poweroff".equals(op)) {
                resp = PowerControl.powerOffResponse(
                        ctx, java.util.Collections.<String, String>emptyMap());
            } else {
                resp = PowerControl.rebootResponse(
                        ctx, java.util.Collections.<String, String>emptyMap());
            }
            String body = resp != null ? resp.body : null;
            if (body != null && body.contains("\"ok\":true")) return null;
        } catch (Exception e) {
            Log.w(TAG, "power function " + op + " failed", e);
        }
        return functionText(lang, failKey, null);
    }

    /** FUNCTION 失敗/動態提示多語言（key 見上；musicNow 的 name 是去副檔名歌名）。
     *  未知語言兜底英文。 */
    private static String functionText(String lang, String key, String name) {
        if ("es".equals(lang)) {
            if ("btOnFail".equals(key)) return "Lo siento, no pude activar el Bluetooth.";
            if ("btOffFail".equals(key)) return "Lo siento, no pude desactivar el Bluetooth.";
            if ("wifiOnFail".equals(key)) return "Lo siento, no pude activar la red Wi-Fi.";
            if ("wifiOffFail".equals(key)) return "Lo siento, no pude desactivar la red Wi-Fi.";
            if ("camNotReady".equals(key)) return "Lo siento, la cámara no está lista.";
            if ("camFail".equals(key)) return "Lo siento, no pude tomar la foto.";
            if ("powerSaveFail".equals(key)) return "Lo siento, no pude entrar en modo de ahorro de energía.";
            if ("powerOffFail".equals(key)) return "Lo siento, no pude apagar el robot.";
            if ("rebootFail".equals(key)) return "Lo siento, no pude reiniciar el robot.";
            if ("musicNotReady".equals(key)) return "Lo siento, la música no está lista.";
            if ("musicEmpty".equals(key)) return "No hay canciones en la carpeta de música.";
            if ("musicNow".equals(key)) return "De acuerdo, reproduciendo " + name + ".";
        } else if ("fr".equals(lang)) {
            if ("btOnFail".equals(key)) return "Désolé, impossible d'activer le Bluetooth.";
            if ("btOffFail".equals(key)) return "Désolé, impossible de désactiver le Bluetooth.";
            if ("wifiOnFail".equals(key)) return "Désolé, impossible d'activer le Wi-Fi.";
            if ("wifiOffFail".equals(key)) return "Désolé, impossible de désactiver le Wi-Fi.";
            if ("camNotReady".equals(key)) return "Désolé, l'appareil photo n'est pas prêt.";
            if ("camFail".equals(key)) return "Désolé, la photo a échoué.";
            if ("powerSaveFail".equals(key)) return "Désolé, impossible d'entrer en mode économie d'énergie.";
            if ("powerOffFail".equals(key)) return "Désolé, impossible d'éteindre le robot.";
            if ("rebootFail".equals(key)) return "Désolé, impossible de redémarrer le robot.";
            if ("musicNotReady".equals(key)) return "Désolé, la musique n'est pas prête.";
            if ("musicEmpty".equals(key)) return "Il n'y a aucune chanson dans le dossier de musique.";
            if ("musicNow".equals(key)) return "D'accord, je joue " + name + ".";
        } else if ("ja".equals(lang)) {
            if ("btOnFail".equals(key)) return "すみません、Bluetoothをオンにできませんでした。";
            if ("btOffFail".equals(key)) return "すみません、Bluetoothをオフにできませんでした。";
            if ("wifiOnFail".equals(key)) return "すみません、Wi-Fiをオンにできませんでした。";
            if ("wifiOffFail".equals(key)) return "すみません、Wi-Fiをオフにできませんでした。";
            if ("camNotReady".equals(key)) return "すみません、カメラの準備ができていません。";
            if ("camFail".equals(key)) return "すみません、撮影に失敗しました。";
            if ("powerSaveFail".equals(key)) return "すみません、省電力モードに入れませんでした。";
            if ("powerOffFail".equals(key)) return "すみません、電源を切れませんでした。";
            if ("rebootFail".equals(key)) return "すみません、再起動できませんでした。";
            if ("musicNotReady".equals(key)) return "すみません、音楽の準備ができていません。";
            if ("musicEmpty".equals(key)) return "音楽フォルダに曲がありません。";
            if ("musicNow".equals(key)) return "わかりました、「" + name + "」を再生します。";
        } else if ("de".equals(lang)) {
            if ("btOnFail".equals(key)) return "Leider konnte ich Bluetooth nicht einschalten.";
            if ("btOffFail".equals(key)) return "Leider konnte ich Bluetooth nicht ausschalten.";
            if ("wifiOnFail".equals(key)) return "Leider konnte ich WLAN nicht einschalten.";
            if ("wifiOffFail".equals(key)) return "Leider konnte ich WLAN nicht ausschalten.";
            if ("camNotReady".equals(key)) return "Leider ist die Kamera nicht bereit.";
            if ("camFail".equals(key)) return "Leider hat das Foto nicht geklappt.";
            if ("powerSaveFail".equals(key)) return "Leider konnte ich den Energiesparmodus nicht aktivieren.";
            if ("powerOffFail".equals(key)) return "Leider konnte ich nicht ausschalten.";
            if ("rebootFail".equals(key)) return "Leider konnte ich nicht neu starten.";
            if ("musicNotReady".equals(key)) return "Leider ist die Musik nicht bereit.";
            if ("musicEmpty".equals(key)) return "Im Musikordner sind keine Lieder.";
            if ("musicNow".equals(key)) return "Verstanden, ich spiele jetzt " + name + ".";
        } else if ("it".equals(lang)) {
            if ("btOnFail".equals(key)) return "Mi dispiace, non riesco ad attivare il Bluetooth.";
            if ("btOffFail".equals(key)) return "Mi dispiace, non riesco a disattivare il Bluetooth.";
            if ("wifiOnFail".equals(key)) return "Mi dispiace, non riesco ad attivare il Wi-Fi.";
            if ("wifiOffFail".equals(key)) return "Mi dispiace, non riesco a disattivare il Wi-Fi.";
            if ("camNotReady".equals(key)) return "Mi dispiace, la fotocamera non è pronta.";
            if ("camFail".equals(key)) return "Mi dispiace, la foto non è riuscita.";
            if ("powerSaveFail".equals(key)) return "Mi dispiace, non sono riuscito ad attivare il risparmio energetico.";
            if ("powerOffFail".equals(key)) return "Mi dispiace, non sono riuscito a spegnere il robot.";
            if ("rebootFail".equals(key)) return "Mi dispiace, non sono riuscito a riavviare il robot.";
            if ("musicNotReady".equals(key)) return "Mi dispiace, la musica non è pronta.";
            if ("musicEmpty".equals(key)) return "Non ci sono canzoni nella cartella della musica.";
            if ("musicNow".equals(key)) return "Va bene, riproduco " + name + ".";
        } else if ("pt".equals(lang)) {
            if ("btOnFail".equals(key)) return "Desculpe, não consegui ativar o Bluetooth.";
            if ("btOffFail".equals(key)) return "Desculpe, não consegui desativar o Bluetooth.";
            if ("wifiOnFail".equals(key)) return "Desculpe, não consegui ativar o Wi-Fi.";
            if ("wifiOffFail".equals(key)) return "Desculpe, não consegui desativar o Wi-Fi.";
            if ("camNotReady".equals(key)) return "Desculpe, a câmera não está pronta.";
            if ("camFail".equals(key)) return "Desculpe, não consegui tirar a foto.";
            if ("powerSaveFail".equals(key)) return "Desculpe, não consegui entrar em modo de economia de energia.";
            if ("powerOffFail".equals(key)) return "Desculpe, não consegui desligar o robô.";
            if ("rebootFail".equals(key)) return "Desculpe, não consegui reiniciar o robô.";
            if ("musicNotReady".equals(key)) return "Desculpe, a música não está pronta.";
            if ("musicEmpty".equals(key)) return "Não há músicas na pasta de música.";
            if ("musicNow".equals(key)) return "Está bem, tocando " + name + ".";
        } else if ("ko".equals(lang)) {
            if ("btOnFail".equals(key)) return "죄송합니다, 블루투스를 켤 수 없습니다.";
            if ("btOffFail".equals(key)) return "죄송합니다, 블루투스를 끌 수 없습니다.";
            if ("wifiOnFail".equals(key)) return "죄송합니다, 와이파이를 켤 수 없습니다.";
            if ("wifiOffFail".equals(key)) return "죄송합니다, 와이파이를 끌 수 없습니다.";
            if ("camNotReady".equals(key)) return "죄송합니다, 카메라가 준비되지 않았습니다.";
            if ("camFail".equals(key)) return "죄송합니다, 사진 촬영에 실패했습니다.";
            if ("powerSaveFail".equals(key)) return "죄송합니다, 절전 모드로 전환하지 못했습니다.";
            if ("powerOffFail".equals(key)) return "죄송합니다, 전원을 끄지 못했습니다.";
            if ("rebootFail".equals(key)) return "죄송합니다, 재부팅하지 못했습니다.";
            if ("musicNotReady".equals(key)) return "죄송합니다, 음악이 준비되지 않았습니다.";
            if ("musicEmpty".equals(key)) return "음악 폴더에 노래가 없습니다.";
            if ("musicNow".equals(key)) return "알겠습니다, " + name + " 재생합니다.";
        } else if ("ru".equals(lang)) {
            if ("btOnFail".equals(key)) return "Извините, не получается включить Bluetooth.";
            if ("btOffFail".equals(key)) return "Извините, не получается выключить Bluetooth.";
            if ("wifiOnFail".equals(key)) return "Извините, не получается включить Wi-Fi.";
            if ("wifiOffFail".equals(key)) return "Извините, не получается выключить Wi-Fi.";
            if ("camNotReady".equals(key)) return "Извините, камера не готова.";
            if ("camFail".equals(key)) return "Извините, не получилось сделать снимок.";
            if ("powerSaveFail".equals(key)) return "Извините, не получилось включить режим энергосбережения.";
            if ("powerOffFail".equals(key)) return "Извините, не получилось выключить питание.";
            if ("rebootFail".equals(key)) return "Извините, не получилось перезагрузиться.";
            if ("musicNotReady".equals(key)) return "Извините, музыка не готова.";
            if ("musicEmpty".equals(key)) return "В папке с музыкой нет песен.";
            if ("musicNow".equals(key)) return "Хорошо, сейчас играет " + name + ".";
        } else if ("zh".equals(lang)) {
            if ("btOnFail".equals(key)) return "抱歉，無法打開藍牙。";
            if ("btOffFail".equals(key)) return "抱歉，無法關閉藍牙。";
            if ("wifiOnFail".equals(key)) return "抱歉，無法打開無線網路。";
            if ("wifiOffFail".equals(key)) return "抱歉，無法關閉無線網路。";
            if ("camNotReady".equals(key)) return "抱歉，相機尚未準備就緒。";
            if ("camFail".equals(key)) return "抱歉，照片拍攝失敗。";
            if ("powerSaveFail".equals(key)) return "抱歉，無法進入省電模式。";
            if ("powerOffFail".equals(key)) return "抱歉，無法執行關機。";
            if ("rebootFail".equals(key)) return "抱歉，無法執行重啟。";
            if ("musicNotReady".equals(key)) return "抱歉，音樂尚未準備就緒。";
            if ("musicEmpty".equals(key)) return "音樂資料夾中沒有歌曲。";
            if ("musicNow".equals(key)) return "好的，正在播放" + name + "。";
        }
        // en + 兜底
        if ("btOnFail".equals(key)) return "Sorry, I couldn't turn on Bluetooth.";
        if ("btOffFail".equals(key)) return "Sorry, I couldn't turn off Bluetooth.";
        if ("wifiOnFail".equals(key)) return "Sorry, I couldn't turn on Wi-Fi.";
        if ("wifiOffFail".equals(key)) return "Sorry, I couldn't turn off Wi-Fi.";
        if ("camNotReady".equals(key)) return "Sorry, the camera isn't ready.";
        if ("camFail".equals(key)) return "Sorry, I couldn't take the picture.";
        if ("powerSaveFail".equals(key)) return "Sorry, I couldn't enter power saving mode.";
        if ("powerOffFail".equals(key)) return "Sorry, I couldn't power off.";
        if ("rebootFail".equals(key)) return "Sorry, I couldn't reboot.";
        if ("musicNotReady".equals(key)) return "Sorry, the music player isn't ready.";
        if ("musicEmpty".equals(key)) return "There are no songs in the music folder.";
        if ("musicNow".equals(key)) return "Okay, now playing " + name + ".";
        return null;
    }

    // "打字當作自己說了這句" - 直接把輸入文字當成語音引擎
    // 已經辨識完的結果, 送去 handleSemanticMatch() 做問法庫
    // 問法配對 (只用主語言那份, 有設對話語言就跟設定，沒有就依輸入文字
    // 有沒有漢字自動判斷用哪份 - 見 handleSemanticMatch), 命中就立即執行
    // 悠聊原本的「TTS200ms動作」流程。
    // 和 speech/inject 不同: 這裡不經任何機身 AIDL (不靠
    // speech_startRecognized()/onSpeech() 這條 "不確定會不會真的觸發辨識"
    // 的路), 純粹是本地 JSON 配對 + 直接呼叫 robot.speech_startTTS()/
    // robot.action_PlayActionName(), 所以不需要 speechReady gate, 只
    // 需要 robot 本身已經 initRobot() 完成 (onCreate() 一開始就做了)。
    // response 即時告訴前端有沒有配對到 (matched/question/type/
    // operation/answer/actionId), 不用等 WebSocket event - 方便對話
    // 界面直接顯示配對結果, 不用一直等 EventBus。
    //
    // match() 找不到問法會回傳一個「聽不懂」的
    // fallback 回應 (不再是 null), 所以 matched:false 分支只
    // 剩「輸入是空白字串」這種 edge case 才會行到。
    public HttpServer.ApiResponse semanticSimulateResponse(Map<String, String> query) {
        String simText = ApiValidator.require(query, "text");
        // 模型 ready：明確指令照行離線語意庫，其他交俾 LLM。
        LocalLlmController llm = localLlm;
        boolean llmReady = llm != null && llm.isReady();
        SemanticMatcherZh.MatchResult simResult =
                llmReady && !llm.isCommandDirectEnabled()
                ? null : handleSemanticMatch(simText, false, llmReady);
        if (llmReady && simResult == null) return startLlmTurn(llm, simText);
        if (simResult == null) {
            return HttpServer.ApiResponse.ok(
                    "{\"ok\":true,\"matched\":false,\"fallback\":false,\"input\":\"" + MainActivity.jsonSafe(simText) + "\"}");
        }
        // fallback:true＝聽不明亂答（台詞池＋隨機動作；TTS/動作照行）。
        // matched 維持 true（沿用舊語義：有東西答就算 matched），前端靠這個旗
        // 做短句靜音窗（見 app-log.js），不影響對話顯示。
        boolean isFallback = !simResult.matched;
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"matched\":true,"
                + "\"fallback\":" + (isFallback ? "true" : "false") + ","
                + "\"llm\":" + simResult.llm + ","
                + "\"input\":\"" + MainActivity.jsonSafe(simText) + "\","
                + "\"question\":\"" + MainActivity.jsonSafe(simResult.question) + "\","
                + "\"type\":\"" + MainActivity.jsonSafe(simResult.type) + "\","
                + "\"operation\":\"" + MainActivity.jsonSafe(simResult.operation) + "\","
                + "\"answer\":\"" + MainActivity.jsonSafe(simResult.answer) + "\","
                + "\"actionId\":\"" + MainActivity.jsonSafe(simResult.actionId) + "\","
                + "\"llmStats\":" + (simResult.llmStatsJson != null ? simResult.llmStatsJson : "null")
                + "}");
    }

    // -- 本地 LLM 串流對話 ---------------------------------------------------

    private final java.util.concurrent.atomic.AtomicBoolean llmTurnBusy =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicInteger llmTurnSeq =
            new java.util.concurrent.atomic.AtomicInteger();

    /** 開一個 LLM 回合；成功回 id，已有回合進行中回 null。 */
    private String launchLlmTurn(final LocalLlmController llm, final String text) {
        // HTTP /llm/generate 唔經 llmTurnBusy，要另外問 controller。
        if (llm.isGenerating()) return null;
        if (!llmTurnBusy.compareAndSet(false, true)) return null;
        final String id = "c" + System.currentTimeMillis() + "-" + llmTurnSeq.incrementAndGet();
        final String lang = dialogueLang != null ? dialogueLang : (looksChinese(text) ? "zh" : "en");
        final java.util.Locale locale = "zh".equals(lang)
                ? java.util.Locale.SIMPLIFIED_CHINESE : new java.util.Locale(lang);
        new Thread(new Runnable() {
            @Override
            public void run() {
                // 同 Vosk decode 一樣升做 audio priority：RK3288 背景 thread 多，
                // MNN prefill／decode 唔好被 UI／HTTP／其他感應器 thread 搶 CPU，
                // 直接影響第一粒 token 出嚟嘅時間（MNN 內部 worker 繼承 nice）。
                try {
                    android.os.Process.setThreadPriority(
                            android.os.Process.THREAD_PRIORITY_AUDIO);
                } catch (Throwable ignore) {
                }
                try {
                    runLlmTurn(llm, text, id, locale);
                } catch (Throwable t) {
                    Log.w(TAG, "local LLM turn failed", t);
                    publishLlm(id, "error", ",\"error\":" + JsonUtil.quote(String.valueOf(t.getMessage())));
                } finally {
                    llmTurnBusy.set(false);
                }
            }
        }, "LlmChatTurn").start();
        return id;
    }

    /** 即刻回 response，內容經 llm_reply event 逐段送出，TTS 逐句讀。 */
    private HttpServer.ApiResponse startLlmTurn(final LocalLlmController llm, final String text) {
        String id = launchLlmTurn(llm, text);
        if (id == null) {
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"busy\":true}");
        }
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"streaming\":true,\"id\":"
                + JsonUtil.quote(id) + "}");
    }

    /** Vosk 成句 server-side 直通：先只查會唔會接手（畀 VoskController 出 asr_result
     *  帶 handled:true），真正開回合由 handleAsrDirect 做。模型未 ready／
     *  生成中一律 false，交返前端原本 semantic_simulate 路（離線語意庫／busy 提示）。 */
    public boolean canHandleAsrDirect(String text) {
        LocalLlmController llm = localLlm;
        // 指令回 false：行返前端 semantic_simulate（執行動作兼出氣泡）。
        return llm != null && llm.isReady() && !llm.isGenerating() && !llmTurnBusy.get()
                && !(llm.isCommandDirectEnabled() && isCommandText(text));
    }

    public boolean handleAsrDirect(String text) {
        LocalLlmController llm = localLlm;
        if (llm == null || !llm.isReady()) return false;
        return launchLlmTurn(llm, text) != null;
    }

    /** 背景預熱 Android TTS 目前語言（第一次 Google TTS voice init 約 3.6s），
     *  喺 Vosk 開聽／app 開機空閒時做，唔阻第一個回覆。 */
    public void warmUpVoiceTts() {
        if (ttsCenter != null) ttsCenter.warmUpStreamVoice();
    }

    private static void publishLlm(String id, String phase, String extra) {
        EventBus.get().publish("llm_reply", "{\"id\":" + JsonUtil.quote(id)
                + ",\"phase\":\"" + phase + "\"" + extra + "}");
    }

    /** LLM 開口時做一個短、無聲嘅手勢；跟 MNN 卡「傾偈手勢」開關，有動作播緊就唔打斷。 */
    private void playTalkGesture() {
        LocalLlmController llm = localLlm;
        if (llm == null || !llm.isTalkGestureEnabled()) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (actionDirect.isPlaying()) return;
                String id = actionDirect.resolveTalkGestureId();
                if (id != null) actionDirect.playActionDirect(id);
            }
        }, "LlmGesture").start();
    }

    private void runLlmTurn(final LocalLlmController llm, String text, final String id,
            final java.util.Locale locale) {
        final long turnStartMs = android.os.SystemClock.elapsedRealtime();
        final long[] firstTokenMs = {-1};
        publishLlm(id, "start", "");
        final int voice = ttsCenter.beginStream();
        final SentenceSplitter splitter = new SentenceSplitter();
        LocalLlmController.GenerateResult r = null;
        final boolean[] gestured = {false};
        try {
            r = llm.chat(text, new LocalLlmController.TokenSink() {
                @Override
                public void onToken(String piece) {
                    if (firstTokenMs[0] < 0) {
                        firstTokenMs[0] = android.os.SystemClock.elapsedRealtime() - turnStartMs;
                    }
                    publishLlm(id, "delta", ",\"delta\":" + JsonUtil.quote(piece));
                    // 俾人撳咗停（speech/stop 等）→ 連生成都停。
                    if (!ttsCenter.isStreamCurrent(voice)) {
                        llm.cancelGeneration();
                        return;
                    }
                    for (String sentence : splitter.add(piece)) {
                        if (!gestured[0]) {
                            gestured[0] = true;
                            playTalkGesture();
                        }
                        ttsCenter.speakStream(voice, sentence, locale);
                    }
                }
            });
            if (r.ok() && ttsCenter.isStreamCurrent(voice)) {
                String rest = splitter.rest();
                // 成句冇句號嘅短回覆喺呢度先出聲，手勢都要喺呢度補。
                if (!gestured[0] && !rest.isEmpty()) playTalkGesture();
                ttsCenter.speakStream(voice, rest, locale);
            }
        } finally {
            ttsCenter.endStream(voice);
        }
        final long totalMs = android.os.SystemClock.elapsedRealtime() - turnStartMs;
        if (!r.ok()) {
            Log.i(TAG, "llm stats id=" + id
                    + " ok=false firstTokenMs=" + firstTokenMs[0]
                    + " totalMs=" + totalMs
                    + " error=" + r.error);
            publishLlm(id, "error", ",\"error\":" + JsonUtil.quote(r.error));
            return;
        }
        final LocalLlmController.GenStats stats = r.stats;
        Log.i(TAG, "llm stats id=" + id
                + " ok=true firstTokenMs=" + firstTokenMs[0]
                + " totalMs=" + totalMs
                + " userChars=" + (text == null ? 0 : text.length())
                + " replyChars=" + (r.reply == null ? 0 : r.reply.length())
                + " stats=" + (stats == null ? "{}" : stats.toJson()));
        publishLlm(id, "done", ",\"reply\":" + JsonUtil.quote(r.reply.trim())
                + (stats == null ? "" : ",\"stats\":" + stats.toJson()));
    }

}


