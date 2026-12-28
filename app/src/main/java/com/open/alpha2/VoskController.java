package com.open.alpha2;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.vosk.LibVosk;
import org.vosk.LogLevel;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Vosk 離線 ASR（語音 tab）。機身已無 iFlytek/Nuance，用 Vosk
 * （alphacephei/vosk-android AAR，armeabi-v7a native，API 21+）頂上。
 *
 * <p>Model 不跟 app（每個約 65MB）：放 sdcard 的 {@code VOSK/}，這裡掃描自動偵測（user 要求）。
 * 掃描根（各自的 VOSK/ 優先）：{@link Environment#getExternalStorageDirectory()}＋{@code /mnt/internal_sd}
 * 頂層目錄，有 {@code am/final.mdl} 就算一個可用 model（id＝目錄名）。
 *
 * <p>流程：{@link #scanModels()} 列出 → {@link #loadModel(String)}（背景 thread，
 * 幾秒＋~200MB RAM，一次只駐留一個）→ {@link #startListening()}（自管
 * capture／decode thread＋AudioRecord 1 秒 buffer＋10 秒 ring，16kHz）→ partial
 * 經 {@code asr_partial} event 即時顯示，final 經沿用的 {@code asr_result} event
 * （前端與打字模擬同一條：user 氣泡＋語意配對＋Android TTS）。
 *
 * <p>開放式辨識（open vocab）：不起限定文法，直接無約束 Recognizer。
 *  幻聽只靠三樣硬編碼：conf 閘定值 0.01／TTS 時停 decode／前端單字不出氣泡。
 *
 * <p>所有 public 方法 thread-safe；heavy 工（load／teardown）自己開 thread，
 * callback post 返 main thread 先發 EventBus（要輕手）。
 */
public final class VoskController {
    private static final String TAG = "VoskController";
    public static final float SAMPLE_RATE = 16000.0f;
    /** 自管 capture／decode pipeline 嘅參數（見 VoskSession javadoc）。
     *  AudioFlinger 個 "RecordThread: buffer overflow" 就係因為舊 SpeechService
     *  只用 0.2 秒 buffer 又喺同一條 thread 做 decode；依家 capture thread 細讀
     *  40ms 入 10 秒 ring，decode 慢都唔會掉音。 */
    private static final int CAPTURE_FRAME_SAMPLES = 640;        // 40ms @16k
    /** 100ms（舊 200ms）：每 chunk 細啲，endpointer 出 final／partial 都早最多 100ms；
     *  Vosk 內部仍然以 200ms frame step 餵特徵，decode 計算量唔會倍增。 */
    private static final int DECODE_CHUNK_SAMPLES = 1600;
    private static final int RING_CAPACITY_SAMPLES = 16000 * 10; // 10 秒
    /** partial 結果最多 120ms 先算一次（正常 100ms chunk；decode 追落後時唔會浪費 CPU）。 */
    private static final long PARTIAL_MIN_INTERVAL_MS = 120;
    /** backlog 超過 0.5 秒就暫時唔算 partial，專心 decode 追返落後進度。 */
    private static final int PARTIAL_SKIP_BACKLOG_SAMPLES = 8000;
    /** Vosk endpointer 調校：預設 rule2/rule3 要 0.5s／1.0s 尾靜音才出 final（用戶
     *  講完要等一秒先見字）。setEndpointerDelays(startMax, end, max) 會將
     *  rule2=end、rule3=end+0.5、rule4=end+1.0（見 vosk-api recognizer.cc），
     *  end=0.30s 即大部份句子約 0.30~0.80s 出 final；startMax 維持開頭靜音 5s，
     *  max=30s 最長一句。 */
    private static final float ENDPOINTER_START_MAX_S = 5.0f;
    private static final float ENDPOINTER_END_S = 0.30f;
    private static final float ENDPOINTER_MAX_S = 30.0f;
    private static final String PREFS_NAME = "robotpanel";
    private static final String PREF_MODEL_ID = "vosk_model_id";
    /** 對話語言（zh/en/es/fr/ja/de/it/pt/ko/ru）：loadModel 成功時記下，開機還原＋status 顯示用。 */
    private static final String PREF_DIALOGUE_LANG = "vosk_dialogue_lang";

    /** 掃描到的一個可用 model（langHint＝中文名，langEn＝英文名，前端跟 UI 語言選顯示）。 */
    public static final class VoskModelInfo {
        public final String id;
        public final String path;
        public final String langHint;
        public final String langEn;
        public final long sizeBytes;
        VoskModelInfo(String id, String path, String langHint, String langEn, long sizeBytes) {
            this.id = id;
            this.path = path;
            this.langHint = langHint;
            this.langEn = langEn;
            this.sizeBytes = sizeBytes;
        }
    }

    public enum State { IDLE, LOADING, READY, LISTENING, ERROR }

    private final Context appContext;
    private volatile State state = State.IDLE;
    private volatile String modelId;
    private volatile String lastError;
    /** 正在載入哪個包（loadModel 起跑的時候記；轉軚／unload／落定清掉，供開工前檢查用）。 */
    private volatile String loadingId;

    // -- 模型下載 (實驗 tab 下載卡，後端直落 zip＋unzip) --
    // 官方 small 模型 catalog（對照 alphacephei.com/vosk/models）：
    // {modelId, url, sizeMb}：sizeMb 是官頁標示（約數，給用戶判斷流量）。
    // 大體積（1G 級）不收：部機 RAM 頂不住。固定 allowlist，不收任意 URL（防 SSRF）。
    private static final String DL_BASE = "https://alphacephei.com/vosk/models/";
    private static final String[][] DL_CATALOG = {
        {"vosk-model-small-cn-0.22", "42"},
        {"vosk-model-small-en-us-0.15", "40"},
        {"vosk-model-small-en-in-0.4", "36"},
        {"vosk-model-small-ru-0.22", "45"},
        {"vosk-model-small-fr-0.22", "41"},
        {"vosk-model-small-de-0.15", "45"},
        {"vosk-model-small-es-0.42", "39"},
        {"vosk-model-small-pt-0.3", "31"},
        {"vosk-model-small-tr-0.3", "35"},
        {"vosk-model-small-vn-0.4", "32"},
        {"vosk-model-small-it-0.22", "48"},
        {"vosk-model-small-nl-0.22", "39"},
        {"vosk-model-small-ca-0.4", "42"},
        {"vosk-model-small-fa-0.42", "53"},
        {"vosk-model-small-ja-0.22", "48"},
        {"vosk-model-small-eo-0.42", "42"},
        {"vosk-model-small-hi-0.22", "42"},
        {"vosk-model-small-cs-0.4-rhasspy", "44"},
        {"vosk-model-small-pl-0.22", "50"},
        {"vosk-model-small-uz-0.22", "49"},
        {"vosk-model-small-ko-0.22", "82"},
        {"vosk-model-br-0.8", "70"},
        {"vosk-model-small-gu-0.42", "100"},
        {"vosk-model-small-tg-0.22", "50"},
        {"vosk-model-small-te-0.42", "58"},
        {"vosk-model-small-ky-0.42", "49"},
        {"vosk-model-small-ka-0.42", "45"},
        {"vosk-model-small-kz-0.42", "58"},
        {"vosk-model-small-uk-v3-nano", "73"},
    };
    // 下載狀態機（同上面 load/listen State 獨立：下載中主 State 照舊 IDLE，不干擾）。
    // idle＝未開始／完成後重置前；downloading／unzipping 進行中；done／error／cancelled 終態。
    private volatile String dlState = "idle";
    private volatile String dlLang; // "cn"/"en"
    private volatile String dlModel; // 完整目錄名
    private volatile int dlProgress = -1; // 0-100，-1＝未知（unzip 中／長度不明）
    private volatile long dlBytes = 0;
    private volatile long dlTotal = -1;
    private volatile String dlError;
    private volatile boolean dlCancel = false;
    private Thread dlThread;
    private Model model;
    private VoskSession session;
    private String grammarJson; // 恆 null（開放式辨識，保留欄位免改 start 流程）
    /** SpeechService 以前喺 main thread 派 callback；依家 decode thread post 返 main，
     *  保持 EventBus／前端行為一致，亦唔會俾慢 WebSocket 拖住 decode。 */
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /** 成句結果 server 側直通 listener（本地 LLM 開住時直接喺 server 起回合，
     *  省 WebSocket→WebView→HTTP 一轉來回；唔使靠前端 triggerSemanticSimulate）。
     *  canHandle 只查狀態（畀 VoskController 先出 asr_result），handle 才真正開工。 */
    public interface FinalListener {
        boolean canHandle(String text);
        void handle(String text);
    }

    private volatile FinalListener finalListener;

    public void setFinalListener(FinalListener l) {
        finalListener = l;
    }

    /** final 平均 word conf 低過這個就當底噪幻聽掉了它 (不發佈、
     *  不入配對；logcat 照留 "low-conf final dropped")。
     *  -1＝未知 (舊 lib／無 result 陣列) 照放行，不誤殺。
     *  定值 0.01：幾乎全放行，只擋極低分垃圾。 */
    private static final double MIN_FINAL_CONF = 0.01;

    public VoskController(Context context) {
        this.appContext = context.getApplicationContext();
        try {
            LibVosk.setLogLevel(LogLevel.WARNINGS);
        } catch (Throwable ignore) {
        }
        // 上次選過的 model（如果還在）背景自動載入，開啟頁面即 ready。
        final String saved = prefs().getString(PREF_MODEL_ID, null);
        if (saved != null && findModelDir(saved) != null) {
            loadModel(saved);
        }
    }

    private SharedPreferences prefs() {
        return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    // -- 掃描 ---------------------------------------------------------------

    /** 掃 {@code VOSK/}（之後兼容舊版的 sdcard 頂層）找模型目錄（標準版 am/final.mdl，或官方扁平包頂層
     *  final.mdl——例 pt-0.3 出廠即扁平，libvosk 原生讀得到，之前驗收卡太嚴
     *  反而將之下載判失敗）。快，哪條 thread call 都得。純檔案 IO，不碰
     *  org.vosk，API 19 都用得（static 是刻意的，等 vosk/models endpoint
     *  在 controller 未起（19 機）都列到表）。 */
    public static List<VoskModelInfo> scanModels() {
        Set<String> roots = new LinkedHashSet<>();
        try {
            File ext = Environment.getExternalStorageDirectory();
            if (ext != null) roots.add(ext.getCanonicalPath());
        } catch (Exception ignore) {
        }
        roots.add("/mnt/internal_sd");
        // VOSK/ 排先；頂層只為兼容舊安裝。同名以 VOSK/ 嗰個為準。
        List<String> scanRoots = new ArrayList<>();
        for (String root : roots) scanRoots.add(new File(root, MODEL_DIR).getPath());
        scanRoots.addAll(roots);
        Set<String> ids = new LinkedHashSet<>();
        List<VoskModelInfo> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String root : scanRoots) {
            File[] dirs;
            try {
                dirs = new File(root).listFiles();
            } catch (Exception e) {
                continue;
            }
            if (dirs == null) continue;
            for (File d : dirs) {
                if (!d.isDirectory()) continue;
                if (!isModelDir(d)) continue;
                String canon;
                try {
                    canon = d.getCanonicalPath();
                } catch (Exception e) {
                    canon = d.getAbsolutePath();
                }
                if (!seen.add(canon) || !ids.add(d.getName())) continue;
                out.add(new VoskModelInfo(d.getName(), canon, guessLang(d.getName()),
                        guessLangEn(d.getName()), dirSize(d)));
            }
        }
        return out;
    }

    private static final String MODEL_DIR = "VOSK";

    /** 目錄算不算可用模型：標準版（am/final.mdl）或官方扁平版（頂層 final.mdl）。 */
    private static boolean isModelDir(File d) {
        if (new File(new File(d, "am"), "final.mdl").isFile()) return true;
        return new File(d, "final.mdl").isFile();
    }

    /** 由 model id parse 語言段 (vosk-model[-small]-xx-...，xx 是語言碼)，
     *  查全表。parse 段兩語版共用（之前 guessLang／guessLangEn 各複製一份）。 */
    private static String[] parseLangSub(String id) {
        String lang = null;
        String sub = null;
        String[] parts = id.toLowerCase(java.util.Locale.US).split("-");
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].equals("model") || parts[i].equals("small")) {
                // 跳過 "model"/"small" 這些固定前綴 (如 vosk-model-small-cn-0.22，
                // 語言段是 "small" 後面那格，不是 "model" 後面)。
                int j = i + 1;
                while (j < parts.length
                        && (parts[j].equals("model") || parts[j].equals("small"))) {
                    j++;
                }
                if (j < parts.length) lang = parts[j];
                if (j + 1 < parts.length && parts[j + 1].matches("[a-z]{2}")) {
                    sub = parts[j + 1];
                }
                break;
            }
        }
        return new String[]{lang, sub};
    }

    private static String guessLang(String id) {
        String[] ls = parseLangSub(id);
        String lang = ls[0];
        String sub = ls[1];
        if (lang == null) return "未知";
        if (lang.equals("en") && "in".equals(sub)) return "印度英文";
        if (lang.equals("ar") && "tn".equals(sub)) return "突尼西亞阿拉伯文";
        String name = LANG_NAMES.get(lang);
        return name != null ? name : "未知 (" + lang + ")";
    }

    private static final java.util.Map<String, String> LANG_NAMES = buildLangNames(false);
    private static final java.util.Map<String, String> LANG_NAMES_EN = buildLangNames(true);

    /** 中英兩表同一個 code 表一次建成（之前兩個 builder 各複製同一份 pairs）。 */
    private static java.util.Map<String, String> buildLangNames(boolean english) {
        // Vosk 官方 models 頁 35 個 small 全覆蓋 (code → 中文名／英文名)。
        String[][] pairs = {
            {"en", "英文", "English"}, {"cn", "中文", "Chinese"}, {"zh", "中文", "Chinese"},
            {"ja", "日文", "Japanese"}, {"ru", "俄文", "Russian"},
            {"fr", "法文", "French"}, {"de", "德文", "German"},
            {"es", "西班牙文", "Spanish"}, {"pt", "葡萄牙文", "Portuguese"},
            {"tr", "土耳其文", "Turkish"},
            {"vn", "越南文", "Vietnamese"}, {"vi", "越南文", "Vietnamese"},
            {"it", "意大利文", "Italian"},
            {"nl", "荷蘭文", "Dutch"}, {"ca", "加泰隆尼亞文", "Catalan"},
            {"ar", "阿拉伯文", "Arabic"},
            {"fa", "波斯文", "Persian"}, {"tl", "菲律賓文", "Filipino"},
            {"uk", "烏克蘭文", "Ukrainian"},
            {"kz", "哈薩克文", "Kazakh"}, {"sv", "瑞典文", "Swedish"},
            {"eo", "世界語", "Esperanto"},
            {"hi", "印地文", "Hindi"}, {"cs", "捷克文", "Czech"},
            {"pl", "波蘭文", "Polish"},
            {"uz", "烏茲別克文", "Uzbek"}, {"ko", "韓文", "Korean"},
            {"br", "布列塔尼文", "Breton"},
            {"gu", "古吉拉特文", "Gujarati"}, {"tg", "塔吉克文", "Tajik"},
            {"te", "泰盧固文", "Telugu"},
            {"ky", "吉爾吉斯文", "Kyrgyz"}, {"ka", "格魯吉亞文", "Georgian"},
        };
        java.util.Map<String, String> m = new java.util.HashMap<>();
        for (String[] p : pairs) m.put(p[0], english ? p[2] : p[1]);
        return m;
    }

    /** guessLang 的英文版（同一個 parse，前端 uiLang＝en 時顯示；catalog/models
     *  帶 langEn，舊客只讀 lang 不受影響）。 */
    private static String guessLangEn(String id) {
        String[] ls = parseLangSub(id);
        String lang = ls[0];
        String sub = ls[1];
        if (lang == null) return "unknown";
        if (lang.equals("en") && "in".equals(sub)) return "Indian English";
        if (lang.equals("ar") && "tn".equals(sub)) return "Tunisian Arabic";
        String name = LANG_NAMES_EN.get(lang);
        return name != null ? name : "unknown (" + lang + ")";
    }

    private static long dirSize(File dir) {
        long total = 0;
        File[] files;
        try {
            files = dir.listFiles();
        } catch (Exception e) {
            return 0;
        }
        if (files == null) return 0;
        for (File f : files) {
            try {
                total += f.isDirectory() ? dirSize(f) : f.length();
            } catch (Exception ignore) {
            }
        }
        return total;
    }

    private static String findModelDir(String id) {
        for (VoskModelInfo m : scanModels()) {
            if (m.id.equals(id)) return m.path;
        }
        return null;
    }

    // -- 載入 -----------------------------------------------------------------

    public synchronized State getState() {
        return state;
    }

    public synchronized String getModelId() {
        return modelId;
    }

    public synchronized String getLastError() {
        return lastError;
    }

    public synchronized boolean isListening() {
        return state == State.LISTENING;
    }

    /** mic／native construction 仍然進行中（stop 之後可能仍 true，等 in-flight start 落定）。 */
    public synchronized boolean isStarting() {
        return starting;
    }

    private void setState(State s, String model, String err) {
        boolean opening;
        synchronized (this) {
            state = s;
            if (model != null) modelId = model;
            lastError = err;
            opening = starting;
        }
        EventBus.get().publish("vosk_state",
                "{\"state\":\"" + s.name().toLowerCase(java.util.Locale.US) + "\""
                        + ",\"model\":" + (modelId == null ? "null"
                                : "\"" + modelId.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
                        + ",\"starting\":" + opening
                        + (err == null ? "" : ",\"message\":\""
                                + err.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
                        + "}");
    }

    /** 背景載入 model（幾秒）。return null＝已開始載入，否則是即時錯誤。
     *  進度／結果經 vosk_state event＋status 查。 */
    public String loadModel(final String id) {
        final String path = findModelDir(id);
        if (path == null) {
            setState(State.ERROR, null, "model not found on sdcard: " + id);
            return "model not found on sdcard: " + id;
        }
        // OOM 熔斷：RK3288 得 1GB RAM，大包（如韓文 252MB）載入的時候給 LMK 靜殺，
        // logcat 什麼都無（不是 Java crash）。載入前驗夠不夠位，不夠即回清晰錯誤，
        // 好過整個 App 突然死亡。舊 model 喺下面 background thread 先 close，所以
        // 這裡嘅 availMem 會偏保守（寧願拒載都好過 LMK 靜殺）。
        long needBytes = 150L * 1024 * 1024;
        try {
            for (VoskModelInfo m : scanModels()) {
                if (id.equals(m.id)) {
                    needBytes = m.sizeBytes + 150L * 1024 * 1024;
                    break;
                }
            }
            android.app.ActivityManager am = (android.app.ActivityManager)
                    appContext.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                android.app.ActivityManager.MemoryInfo mi =
                        new android.app.ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                if (mi.availMem < needBytes) {
                    String msg = "low memory, refuse to load " + id + " (need "
                            + (needBytes / 1048576) + "MB, avail "
                            + (mi.availMem / 1048576) + "MB)";
                    setState(State.ERROR, null, msg);
                    return msg;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "loadModel memory check failed", t);
        }
        final VoskSession oldSession;
        final Model oldModel;
        synchronized (this) {
            if (state == State.LOADING) return "already loading";
            // 舊 session／model 而家由呢條 load thread 擁有。世代一 bump，in-flight
            // start 落定會自我收拾；佢仲揸住 audioInitLock 嘅話，下面排隊等佢完
            // 先 close model（唔會 use-after-free）。
            listenGen++;
            oldSession = session;
            session = null;
            oldModel = model;
            model = null;
            grammarJson = null;
            state = State.LOADING;
            loadingId = id;
            lastError = null;
        }
        EventBus.get().publish("vosk_state",
                "{\"state\":\"loading\",\"model\":\"" + id.replace("\"", "\\\"") + "\"}");
        new Thread(new Runnable() {
            @Override
            public void run() {
                synchronized (audioInitLock) {
                    // 舊 session／model 一定要收，即使已經被 unload／新 load supersede：
                    // 佢哋而家由這條 thread 擁有（上面已經喺 this 入面 detach 咗）。
                    stopParts(oldSession);
                    closeModel(oldModel);
                    // 開工前再驗一次：轉軚／unload 過就不要白白 mmap 幾百 MB
                    //（幾個大包一起載入，哪個贏哪個輸看彩數，見實測）。
                    synchronized (VoskController.this) {
                        if (state != State.LOADING || !id.equals(loadingId)) return;
                    }
                    try {
                        Model m = new Model(path);
                        String grammar = buildGrammar(id);
                        synchronized (VoskController.this) {
                            // 載入期間被 unload／load 過就丟掉這個（認埋 id：慢那個後完成不可以搶贏新包）。
                            if (state != State.LOADING || !id.equals(loadingId)) {
                                try {
                                    m.close();
                                } catch (Throwable ignore) {
                                }
                                return;
                            }
                            model = m;
                            grammarJson = grammar;
                            loadingId = null;
                        }
                        android.content.SharedPreferences.Editor ed = prefs().edit();
                        ed.putString(PREF_MODEL_ID, id);
                        String mappedLang = langOfModelId(id);
                        if (mappedLang != null) {
                            // model 即語言：換 model 一併記下對話語言，等 status／前端不用估。
                            ed.putString(PREF_DIALOGUE_LANG, mappedLang);
                        }
                        ed.apply();
                        Log.i(TAG, "model loaded: " + id
                                + (grammar != null ? " (grammar constrained)" : " (open vocab)"));
                        setState(State.READY, id, null);
                    } catch (Throwable e) {
                        Log.w(TAG, "loadModel failed: " + id, e);
                        boolean current;
                        synchronized (VoskController.this) {
                            current = state == State.LOADING && id.equals(loadingId);
                            if (current) loadingId = null;
                        }
                        if (current) {
                            setState(State.ERROR, null, "load failed: " + e.getMessage());
                        }
                    }
                }
            }
        }, "VoskLoad").start();
        return null;
    }

    /** model id → 對話語言（zh/en/es/fr/ja/de/it/pt/ko/ru；認不到回 null）。與 buildGrammar 之前內聯
     *  那串 contains 逐字一樣，抽出來等 vosk/load 同步配對語言都用同一套。
     *  注意 "es" 本身太易撞（test/best 都有 es），一定要加邊界先認
     *  （spanish/español/-es-/es- 開頭/-es 結尾/成個就是 es）。
     *  "fr" 一樣太易撞（from 都有 fr），同樣要加邊界先認。
     *  "ja" 都要加邊界先認（major/january 都有 ja）。
     *  新五語一樣：de 易撞（model/made 都有 de）、it 易撞（with/city 都有 it）、
     *  pt 易撞（empty 都有 pt）、ko/ru 都要加邊界，先認全名再認邊界 code。 */
    static String langOfModelId(String id) {
        if (id == null) return null;
        String lower = id.toLowerCase(java.util.Locale.US);
        if (lower.contains("cn") || lower.contains("zh") || lower.contains("mandarin")) return "zh";
        if (lower.contains("spanish") || lower.contains("espa")) return "es";
        if (lower.contains("-es-") || lower.startsWith("es-") || lower.endsWith("-es")
                || lower.endsWith("_es") || lower.equals("es")) return "es";
        if (lower.contains("french") || lower.contains("fran")) return "fr";
        if (lower.contains("-fr-") || lower.startsWith("fr-") || lower.endsWith("-fr")
                || lower.endsWith("_fr") || lower.equals("fr")) return "fr";
        if (lower.contains("japanese") || lower.contains("japan")) return "ja";
        if (lower.contains("-ja-") || lower.startsWith("ja-") || lower.endsWith("-ja")
                || lower.endsWith("_ja") || lower.equals("ja")) return "ja";
        if (lower.contains("german") || lower.contains("deutsch")) return "de";
        if (lower.contains("-de-") || lower.startsWith("de-") || lower.endsWith("-de")
                || lower.endsWith("_de") || lower.equals("de")) return "de";
        if (lower.contains("italian") || lower.contains("italiano")) return "it";
        if (lower.contains("-it-") || lower.startsWith("it-") || lower.endsWith("-it")
                || lower.endsWith("_it") || lower.equals("it")) return "it";
        if (lower.contains("portuguese") || lower.contains("portugues")) return "pt";
        if (lower.contains("-pt-") || lower.startsWith("pt-") || lower.endsWith("-pt")
                || lower.endsWith("_pt") || lower.equals("pt")) return "pt";
        if (lower.contains("korean") || lower.contains("korea")) return "ko";
        if (lower.contains("-ko-") || lower.startsWith("ko-") || lower.endsWith("-ko")
                || lower.endsWith("_ko") || lower.equals("ko")) return "ko";
        if (lower.contains("russian")) return "ru";
        if (lower.contains("-ru-") || lower.startsWith("ru-") || lower.endsWith("-ru")
                || lower.endsWith("_ru") || lower.equals("ru")) return "ru";
        if (lower.contains("en")) return "en";
        return null;
    }

    /** 目前對話語言（zh/en/es/fr/ja/de/it/pt/ko/ru）：上次 load 記下的；未記過就由目前 model 推斷（都沒有就 zh）。
     *  語言跟 model 行——模型鍵就是語言鍵，不用使用者另外選。 */
    public String getDialogueLang() {
        try {
            String v = prefs().getString(PREF_DIALOGUE_LANG, null);
            if ("zh".equals(v) || "en".equals(v) || "es".equals(v) || "fr".equals(v) || "ja".equals(v)
                    || "de".equals(v) || "it".equals(v) || "pt".equals(v) || "ko".equals(v) || "ru".equals(v)) return v;
            String m = langOfModelId(modelId);
            if (m != null) return m;
        } catch (Throwable ignore) {}
        return "zh";
    }

    /** 起限定文法已移除：現在一律開放式辨識（open vocab），直接回 null。絕不 throw。 */
    private String buildGrammar(String id) {
        return null;
    }

    /** 丟掉個 model（不清 prefs 記住的選擇）。 */
    public void unload() {
        VoskSession s;
        Model m;
        synchronized (this) {
            // 連 in-flight start 一齊作廢：佢落定見到世代唔同會自己收拾，唔會 assign。
            listenGen++;
            s = session;
            session = null;
            m = model;
            model = null;
            grammarJson = null;
            state = State.IDLE;
            modelId = null;
            loadingId = null;
            lastError = null;
        }
        EventBus.get().publish("vosk_state", "{\"state\":\"idle\",\"model\":null}");
        teardownAsync(s, m);
    }

    /** 背景收 native 資源（唔喺 main／HTTP 線程 join recognizer thread）。
     *  同 loadModel 嘅 model close 都用 audioInitLock 互斥，避免 recognizer 仲用緊
     *  個 model 就俾人 close（use-after-free）。 */
    private void teardownAsync(final VoskSession s, final Model m) {
        if (s == null && m == null) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                synchronized (audioInitLock) {
                    stopParts(s);
                    closeModel(m);
                }
            }
        }, "VoskTeardown");
        t.setDaemon(true);
        t.start();
    }

    /** 停止＋釋放一個 session（停 recorder、join capture／decode thread、release
     *  AudioRecord、close Recognizer）。可以喺鎖外慢慢做；要同 model close 互斥
     *  （caller 拎 audioInitLock）。 */
    private void stopParts(VoskSession s) {
        if (s != null) s.stopAndRelease();
    }

    private static void closeModel(Model m) {
        if (m != null) {
            try {
                m.close();
            } catch (Throwable ignore) {
            }
        }
    }

    // -- 聆聽 -----------------------------------------------------------------

    /** start 進行中旗（native construction 未完；stop 唔會清，等佢自然落定）。
     *  與 state 分開：stop 之後 status 可以係 READY 但 starting=true，start 見旗即回
     *  "starting, try later"，唔會再排一條 thread 等 audioInitLock（logcat 見過第二條
     *  start 等 42 秒）。讀寫一律經鎖。 */
    private boolean starting = false;

    /** 每次 start／stop／load／unload 遞增（經鎖）。start 落定時世代唔同即知中途
     *  有人停過／轉過包，會收拾自己唔 assign，避免舊 start 蓋新 session；亦保證
     *  loadModel close 舊 model 之前，in-flight start 已經放手。 */
    private long listenGen = 0;

    /** native 重活互斥（Recognizer／Service construction＋Model.close 不要一起做；
     *  與主 monitor 分開，不握住它等幾十秒。拿鎖次序：audio→main（audio 入面可以
     *  短暫取 main 驗世代／assign；任何地方都唔可以反過來揸住 main 等 audio，
     *  否則 construction 卡住時又會拖死停機／status）。 */
    private final Object audioInitLock = new Object();

    /**
     * 開始聆聽。return null＝已開始，否則是錯誤字串（model 未載入／已在聽／mic 開不到）。
     *  <b>唔 synchronized</b>：慢 construction（AudioRecord.native_setup 實測 51 秒）
     *  只揸 audioInitLock，唔好握住主 monitor，否則 stop／status／load／start 全部排隊
     *  （見 logcat 08:06:40 stop 等 51.161s、08:06:49 start 等 42.189s）。
     *  結果經 asr_partial（即時）／asr_result（成句，沿用舊管線：氣泡＋語意配對＋TTS）。
     */
    public String startListening() {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return "low battery power lock"; // 低電量鎖
        return startListeningLocked();
    }

    /** 開始聆聽內部實作（完整問法文法）。慢 construction（mic check＋Recognizer
     *  native＋Service＋AudioRecord open，忙麥克風的時候幾十秒）放鎖外，只用 audioInitLock
     *  互斥，不握主 monitor；落定先取鎖驗世代＋assign。start 中的時候再按回
     *  "starting, try later"。 */
    private String startListeningLocked() {
        final Model snapModel;
        final String snapGrammar;
        final long gen;
        synchronized (this) {
            if (state == State.LISTENING) return null;
            if (state != State.READY || model == null) {
                return state == State.LOADING ? "model loading, try later" : "load a model first";
            }
            if (starting) return "starting, try later";
            starting = true;
            gen = ++listenGen;
            snapModel = model;
            snapGrammar = grammarJson;
        }
        // mic 預檢：部機不支援 16kHz capture 就不要開（開了都是垃圾/[unk]）。
        // 與 SpeechService 內部同一個參數（MONO／PCM16）。
        try {
            int minBuf = AudioRecord.getMinBufferSize(16000,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) {
                finishStarting();
                return "mic does not support 16kHz mono PCM (minBuf=" + minBuf + ")";
            }
            Log.i(TAG, "mic 16kHz check ok, minBuf=" + minBuf);
        } catch (Throwable e) {
            Log.w(TAG, "mic check failed", e);
            finishStarting();
            return "mic check failed: " + e.getMessage();
        }
        VoskSession created = null;
        boolean assigned = false;
        try {
            synchronized (audioInitLock) {
                Recognizer rec = null;
                AudioRecord ar = null;
                try {
                    if (snapGrammar != null) {
                        Recognizer g;
                        try {
                            g = new Recognizer(snapModel, SAMPLE_RATE, snapGrammar);
                        } catch (Throwable e) {
                            Log.w(TAG, "grammar recognizer failed, fallback open vocab", e);
                            g = new Recognizer(snapModel, SAMPLE_RATE);
                        }
                        rec = g;
                    } else {
                        rec = new Recognizer(snapModel, SAMPLE_RATE);
                    }
                    // 提早出 final：尾靜音唔使等預設 0.5~1.0 秒。
                    try {
                        rec.setEndpointerDelays(ENDPOINTER_START_MAX_S, ENDPOINTER_END_S,
                                ENDPOINTER_MAX_S);
                    } catch (Throwable ignore) {
                        // 舊版 lib 無此 method 就照用預設
                    }
                    // word 置信度：final JSON 先有 result/conf 陣列，先做到噪音閘
                    // (見 onVoskFinal；底噪幻聽通常低分，真人說話高分)。舊版 lib 無
                    // 這個 method 就當無事 (fail-open，下面 avgWordConf 回 -1 照放行)。
                    try {
                        rec.setWords(true);
                    } catch (Throwable ignore) {
                    }
                    // endpointer 調校已移除：Recognizer 一律用 library 預設（之前跟 persist 偏好）。
                    // AudioRecord：source/MONO/PCM16/16k 同舊 SpeechService 一樣，但 buffer
                    // 放大到 1 秒（舊版硬編碼 0.2 秒），再交比 capture thread 細讀落 ring。
                    int minBuf2 = AudioRecord.getMinBufferSize(16000,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT);
                    int bufBytes = Math.max(minBuf2 > 0 ? minBuf2 * 4 : 0, 16000 * 2);
                    ar = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
                            16000, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, bufBytes);
                    if (ar.getState() != AudioRecord.STATE_INITIALIZED) {
                        throw new java.io.IOException("Failed to initialize recorder (state="
                                + ar.getState() + ")");
                    }
                    ar.startRecording();
                    if (ar.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                        throw new java.io.IOException("Failed to start recording");
                    }
                    created = new VoskSession(rec, ar, gen);
                    created.start();
                } catch (Throwable e) {
                    if (created != null) {
                        stopParts(created);
                    } else {
                        if (ar != null) {
                            try {
                                ar.release();
                            } catch (Throwable ignore) {
                            }
                        }
                        if (rec != null) {
                            try {
                                rec.close();
                            } catch (Throwable ignore) {
                            }
                        }
                    }
                    throw e;
                }
                // 落定：喺 audioInitLock 入面驗世代＋assign／收拾。loadModel close
                // model 都要排 audioInitLock，所以呢度未放手之前佢唔會 close 走個 model。
                synchronized (this) {
                    if (gen == listenGen && state == State.READY) {
                        session = created;
                        state = State.LISTENING;
                        lastError = null;
                        assigned = true;
                    }
                    starting = false;
                }
                if (!assigned) {
                    // 被 stop／load／unload 中途取消：喺 audioInitLock 入面收，
                    // 唔會同 model close 撞。收完推一次 state，等前端清走「啟動中」。
                    stopParts(created);
                    publishState();
                    return "stopped";
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "startListening failed", e);
            finishStarting();
            return "mic start failed: " + e.getMessage();
        }
        EventBus.get().publish("vosk_state",
                "{\"state\":\"listening\",\"model\":\"" + escape(modelId == null ? "" : modelId)
                        + "\",\"starting\":false}");
        return null;
    }

    /** 起步失敗／預檢失敗：清 starting（construction 已經完，唔會有新 start 排喺後面），
     *  推 event 等前端唔好停留喺「啟動中」。 */
    private void finishStarting() {
        synchronized (this) {
            starting = false;
        }
        publishState();
    }

    /** 呢個 callback 係咪仍然屬於目前 session（舊 service 收尾時彈返嚟嘅 result／error 要掉）。 */
    private boolean isCurrentSession(long gen) {
        synchronized (this) {
            return gen == listenGen && state == State.LISTENING;
        }
    }

    /** capture／decode thread 出錯：作廢呢個 session 並背景收 resources（唔好喺
     *  call 呢個 method 嘅 thread 上 join 自己）。 */
    private void abortSession(long gen, String msg) {
        VoskSession s;
        synchronized (this) {
            if (gen != listenGen) return;
            listenGen++;
            s = session;
            session = null;
            if (state == State.LISTENING) state = State.READY;
        }
        teardownAsync(s, null);
        setState(State.READY, null, msg);
    }

    /** 整句結果：沿用舊管線（氣泡＋語意配對＋TTS）。
     *  跑喺 main thread（decode thread post 返嚟）。絕不 throw。
     *  認可度閘定值 0.01 - 平均 word conf 低過即當底噪掉了
     *  (不發佈不配對；未知 conf 回 -1 照放行)。 */
    private void onVoskFinal(String hypothesis) {
        try {
            String text = transcript(hypothesis, "text");
            if (text == null || text.isEmpty()) return;
            double conf = avgWordConf(hypothesis);
            if (conf >= 0 && conf < MIN_FINAL_CONF) {
                Log.i(TAG, "low-conf final dropped (" + conf + "): " + text);
                return;
            }
            // 斷症用：log 下認到什麼＋多少分（EventBus 只帶去前端，logcat 看不到內容）。
            Log.i(TAG, "final: " + text + " conf="
                    + (conf < 0 ? "?" : String.format("%.2f", conf)));
            // 單字 final 同前端一樣唔觸發（見 app-log.js cleanAsr.length < 2）。
            boolean handled = false;
            FinalListener l = finalListener;
            if (l != null && text.length() >= 2) {
                try {
                    handled = l.canHandle(text);
                } catch (Throwable t) {
                    Log.w(TAG, "final listener canHandle failed", t);
                }
            }
            EventBus.get().publish("asr_result",
                    "{\"text\":\"" + escape(text) + "\",\"handled\":" + handled + "}");
            // 先出 asr_result（user 氣泡）再真正開 LLM 回合，避免 llm_reply start 氣泡早到。
            if (handled) {
                try {
                    l.handle(text);
                } catch (Throwable t) {
                    Log.w(TAG, "final listener handle failed", t);
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "onVoskFinal failed", e);
        }
    }

    /** final JSON result 陣列平均 word conf；無 result 陣列／解析失敗
     *  回 -1 (未知，呼叫方照放行)。 */
    private static double avgWordConf(String json) {
        if (json == null) return -1;
        try {
            JSONArray arr = new JSONObject(json).optJSONArray("result");
            if (arr == null || arr.length() == 0) return -1;
            double sum = 0;
            int n = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject w = arr.optJSONObject(i);
                if (w == null) continue;
                double c = w.optDouble("conf", -1);
                if (c >= 0) {
                    sum += c;
                    n++;
                }
            }
            return n == 0 ? -1 : sum / n;
        } catch (Exception e) {
            return -1;
        }
    }

    /** 回 true＝CPU 要讓俾其他嘢（LLM 生成中），暫停 decode。 */
    public interface BusyProbe {
        boolean isBusy();
    }

    private volatile BusyProbe busyProbe;

    public void setBusyProbe(BusyProbe probe) {
        busyProbe = probe;
    }

    private boolean isCpuBusy() {
        BusyProbe p = busyProbe;
        return p != null && p.isBusy();
    }

    /** TTS 播音時 pause 回來（不放 mic、capture 照讀走，只是唔餵 Vosk），播完 resume。
     *  不在聽就 no-op。 */
    public void setPaused(boolean paused) {
        VoskSession s;
        synchronized (this) {
            if (session == null || state != State.LISTENING) return;
            s = session;
        }
        s.setPaused(paused);
    }

    /** TTS 開始播：即 pause decode (與 setPaused(true)）。 */
    public void onTtsStarted() {
        setPaused(true);
    }

    /** TTS 播完：即 resume decode。 */
    public void onTtsFinished() {
        setPaused(false);
    }

    public String stopListening() {
        stopSession(0);
        return null;
    }

    /** gen=0＝無條件停目前 session；否則只停指定世代。拆主 monitor 做：capture 完
     *  即放主 monitor，停 thread／join 喺主 monitor 外（但仍包 audioInitLock，確保
     *  Recognizer.close 唔會同 Model.close 撞）。starting 故意唔清——in-flight start
     *  仍然揸住支咪開緊，清咗就會有第二條 thread 再排入 audioInitLock。 */
    private void stopSession(long onlyGen) {
        VoskSession s;
        synchronized (this) {
            if (onlyGen != 0 && onlyGen != listenGen) return;
            listenGen++;
            s = session;
            session = null;
            if (state == State.LISTENING || model != null) {
                state = model != null ? State.READY : State.IDLE;
            }
        }
        if (s != null) {
            synchronized (audioInitLock) {
                stopParts(s);
            }
        }
        // server 側停 (如讓 mic 給小智) 都要推 event，前端才會關燈。
        publishState();
    }

    /**
     * 一次聆聽 session：自己開 AudioRecord（1 秒大 buffer）＋兩條 thread（capture／decode），
     * 中間用 10 秒環形 buffer 解耦。
     *
     * <p>點解唔用 Vosk 個 SpeechService：佢個 AudioRecord buffer 硬編碼做
     * round(sampleRate * 0.2) = 3200 samples（6.4KB／200ms），而且 decode 同 read
     * 喺同一條 thread。Logcat（2026121615）喺 Vosk 開咪時不停見
     * 「AudioFlinger RecordThread: buffer overflow」（AOSP 呢句每 5 秒 throttle
     * 一次，即係成段時間都追唔切、持續掉音）：RK3288 一講嘢 decode 慢過實時，
     * 200ms buffer 一滿就被 AudioFlinger 掉資料，句子講到一半被 drop，認出嚟就
     * 係「吗」、「你 今天 了」、「放」呢類碎片。依家 capture thread 只做 read
     * （AudioRecord 自己 1 秒 buffer＋40ms 細讀），永遠唔會俾 decode 卡住；
     * decode 慢嗰陣由 10 秒 ring 頂住，靜音時再追返落後進度，唔會再掉音。
     * 每 10 秒 log 一次 decode 速度／backlog／mic 電平方便下次 log 斷症。
     */
    private final class VoskSession {
        private final Recognizer rec;
        private final AudioRecord recorder;
        private final long gen;

        private final short[] ring = new short[RING_CAPACITY_SAMPLES];
        private int ringHead, ringTail, ringCount; // guarded by ringLock
        private final Object ringLock = new Object();

        private final short[] decodeBuf = new short[DECODE_CHUNK_SAMPLES];
        private volatile boolean stop;
        private volatile boolean paused;
        /** ring 滿掉走舊音訊之後，decode 下一 chunk 前 reset Recognizer，唔好將
         *  中間有缺口的兩段音當成連續一句解。 */
        private volatile boolean resetNeeded;
        private Thread captureThread;
        private Thread decodeThread;

        // 統計（ringLock 保護）：log 用，睇 decode 追唔追得上、mic 幾大聲。
        private long capturedSamples;
        private long decodedSamples;
        private long droppedSamples;
        private long decodeNanos;
        private long energySumSq;
        private long energySamples;

        VoskSession(Recognizer rec, AudioRecord recorder, long gen) {
            this.rec = rec;
            this.recorder = recorder;
            this.gen = gen;
        }

        void start() {
            captureThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    captureLoop();
                }
            }, "VoskCapture");
            decodeThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    decodeLoop();
                }
            }, "VoskDecode");
            captureThread.start();
            decodeThread.start();
        }

        void setPaused(boolean p) {
            if (paused == p) return;
            paused = p;
            synchronized (ringLock) {
                if (p) {
                    // TTS 期間嘅音唔餵 Vosk；pause 前已排隊嘅都丟，避免 resume 解返舊聲。
                    ringHead = ringTail = ringCount = 0;
                }
                ringLock.notifyAll();
            }
        }

        private void captureLoop() {
            try {
                try {
                    android.os.Process.setThreadPriority(
                            android.os.Process.THREAD_PRIORITY_AUDIO);
                } catch (Throwable ignore) {
                }
                final short[] buf = new short[CAPTURE_FRAME_SAMPLES];
                while (!stop) {
                    int n = recorder.read(buf, 0, buf.length);
                    if (n < 0) {
                        if (!stop) abortSession(gen, "mic read failed: " + n);
                        return;
                    }
                    if (n == 0 || stop || paused || isCpuBusy()) continue;
                    long sumSq = 0;
                    for (int i = 0; i < n; i++) {
                        int v = buf[i];
                        sumSq += (long) v * v;
                    }
                    int droppedNow = 0;
                    synchronized (ringLock) {
                        capturedSamples += n;
                        energySumSq += sumSq;
                        energySamples += n;
                        // 寫入 ring；唔夠位就丟最舊（正常 10 秒 buffer 唔會滿）。
                        if (ringCount + n > ring.length) {
                            int drop = ringCount + n - ring.length;
                            ringHead = (ringHead + drop) % ring.length;
                            ringCount -= drop;
                            droppedSamples += drop;
                            droppedNow = drop;
                            resetNeeded = true;
                        }
                        int tail = ringTail;
                        int first = Math.min(n, ring.length - tail);
                        System.arraycopy(buf, 0, ring, tail, first);
                        if (first < n) {
                            System.arraycopy(buf, first, ring, 0, n - first);
                        }
                        ringTail = (tail + n) % ring.length;
                        ringCount += n;
                        ringLock.notifyAll();
                    }
                    if (droppedNow > 0) {
                        Log.w(TAG, "audio ring overflow: dropped " + droppedNow
                                + " samples (decode too slow)");
                    }
                }
            } catch (Throwable t) {
                if (!stop) {
                    Log.w(TAG, "capture failed", t);
                    abortSession(gen, "mic capture failed: " + t.getMessage());
                }
            }
        }

        private void decodeLoop() {
            long lastStatsMs = SystemClock.elapsedRealtime();
            long lastStatsDecodeNanos = 0;
            long lastStatsDecoded = 0;
            long lastPartialMs = 0;
            try {
                try {
                    // decode 同 capture 一樣 audio priority：UI／HTTP／其他 app thread
                    // 忙嘅時候都唔會搶走餵 Vosk 嘅 CPU（之前 decode 慢會積 backlog）。
                    android.os.Process.setThreadPriority(
                            android.os.Process.THREAD_PRIORITY_AUDIO);
                } catch (Throwable ignore) {
                }
                while (!stop) {
                    final int n = DECODE_CHUNK_SAMPLES;
                    // LLM 生成中：丟掉已排隊嘅音，之後 reset，唔好將前後兩段駁埋解。
                    // 用 poll 而唔用 setPaused，免得 TTS 播完 resume 咗個仲生成緊嘅 LLM。
                    if (isCpuBusy()) {
                        synchronized (ringLock) {
                            ringHead = ringTail = ringCount = 0;
                            resetNeeded = true;
                            ringLock.wait(100);
                        }
                        continue;
                    }
                    synchronized (ringLock) {
                        while (!stop && !isCpuBusy() && (paused || ringCount < n)) {
                            ringLock.wait(100);
                        }
                        if (stop) return;
                        if (isCpuBusy()) continue;
                        int head = ringHead;
                        int first = Math.min(n, ring.length - head);
                        System.arraycopy(ring, head, decodeBuf, 0, first);
                        if (first < n) {
                            System.arraycopy(ring, 0, decodeBuf, first, n - first);
                        }
                        ringHead = (head + n) % ring.length;
                        ringCount -= n;
                    }
                    if (paused) continue; // pause 啱啱落：唔餵呢 chunk 好過餵 TTS 聲
                    if (resetNeeded) {
                        resetNeeded = false;
                        try {
                            rec.reset();
                        } catch (Throwable ignore) {
                        }
                    }
                    long t0 = System.nanoTime();
                    boolean end = rec.acceptWaveForm(decodeBuf, n);
                    if (end) {
                        final String json = rec.getResult();
                        if (json != null && isCurrentSession(gen)) {
                            mainHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (isCurrentSession(gen)) onVoskFinal(json);
                                }
                            });
                        }
                    } else {
                        long nowMs = SystemClock.elapsedRealtime();
                        boolean backlogged;
                        synchronized (ringLock) {
                            backlogged = ringCount > PARTIAL_SKIP_BACKLOG_SAMPLES;
                        }
                        if (!backlogged && nowMs - lastPartialMs >= PARTIAL_MIN_INTERVAL_MS) {
                            String text = transcript(rec.getPartialResult(), "partial");
                            if (text != null && !text.isEmpty() && isCurrentSession(gen)) {
                                final String payload = "{\"text\":\"" + escape(text) + "\"}";
                                mainHandler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (isCurrentSession(gen)) {
                                            EventBus.get().publish("asr_partial", payload);
                                        }
                                    }
                                });
                            }
                            lastPartialMs = nowMs;
                        }
                    }
                    // decodeBusy 包埋 getResult／getPartialResult（之前只計 acceptWaveForm，
                    // 睇落冇咁貼近 decode thread 實際佔用）。
                    long dt = System.nanoTime() - t0;
                    synchronized (ringLock) {
                        decodedSamples += n;
                        decodeNanos += dt;
                    }
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastStatsMs >= 10000) {
                        synchronized (ringLock) {
                            logStatsLocked(now, lastStatsMs,
                                    lastStatsDecodeNanos, lastStatsDecoded);
                            lastStatsDecodeNanos = decodeNanos;
                            lastStatsDecoded = decodedSamples;
                        }
                        lastStatsMs = now;
                    }
                }
            } catch (InterruptedException ie) {
                // stopAndRelease interrupt：正常收工
            } catch (Throwable t) {
                if (!stop) {
                    Log.w(TAG, "decode failed", t);
                    abortSession(gen, "decode failed: " + t.getMessage());
                }
            }
        }

        private void logStatsLocked(long nowMs, long prevMs,
                long prevDecodeNanos, long prevDecoded) {
            long dtMs = Math.max(1L, nowMs - prevMs);
            long decoded = Math.max(0L, decodedSamples - prevDecoded);
            long busyMs = Math.max(0L, (decodeNanos - prevDecodeNanos) / 1000000L);
            long audioMs = decoded * 1000L / 16000L;
            long backlogMs = ringCount * 1000L / 16000L;
            double db = -120.0;
            if (energySamples > 0) {
                double rms = Math.sqrt((double) energySumSq / (double) energySamples)
                        / 32768.0;
                db = rms > 0.0 ? 20.0 * Math.log10(rms) : -120.0;
            }
            Log.i(TAG, "asr stats: audio=" + audioMs + "ms/" + dtMs + "ms"
                    + " decodeBusy=" + busyMs + "ms"
                    + " backlog=" + backlogMs + "ms"
                    + " dropped=" + droppedSamples + "samples"
                    + " mic=" + String.format(java.util.Locale.US, "%.1f", db) + "dBFS");
            energySumSq = 0;
            energySamples = 0;
        }

        void stopAndRelease() {
            stop = true;
            paused = false;
            synchronized (ringLock) {
                ringLock.notifyAll();
            }
            try {
                recorder.stop();
            } catch (Throwable ignore) {
            }
            if (captureThread != null) {
                captureThread.interrupt();
                joinQuietly(captureThread, 5000);
            }
            if (decodeThread != null) {
                decodeThread.interrupt();
                joinQuietly(decodeThread, 5000);
            }
            boolean captureDead = captureThread == null || !captureThread.isAlive();
            boolean decodeDead = decodeThread == null || !decodeThread.isAlive();
            if (captureDead) {
                try {
                    recorder.release();
                } catch (Throwable ignore) {
                }
            } else {
                Log.w(TAG, "capture thread still alive; skip AudioRecord.release");
            }
            if (decodeDead) {
                try {
                    rec.close();
                } catch (Throwable ignore) {
                }
            } else {
                Log.w(TAG, "decode thread still alive; skip Recognizer.close");
            }
            long captured, decoded, dropped;
            synchronized (ringLock) {
                captured = capturedSamples;
                decoded = decodedSamples;
                dropped = droppedSamples;
            }
            Log.i(TAG, "session ended: captured=" + (captured * 1000L / 16000L) + "ms"
                    + " decoded=" + (decoded * 1000L / 16000L) + "ms"
                    + " dropped=" + dropped + "samples");
        }

        private void joinQuietly(Thread t, long maxMs) {
            try {
                t.join(maxMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 目前 state＋model 推 vosk_state（前端關燈／轉字用）。 */
    private void publishState() {
        State s;
        String mid;
        boolean opening;
        synchronized (this) {
            s = state;
            mid = modelId;
            opening = starting;
        }
        EventBus.get().publish("vosk_state",
                "{\"state\":\"" + s.name().toLowerCase(java.util.Locale.US) + "\""
                        + ",\"model\":" + (mid == null ? "null" : "\"" + escape(mid) + "\"")
                        + ",\"starting\":" + opening
                        + "}");
    }

    public void shutdown() {
        if ("downloading".equals(dlState) || "unzipping".equals(dlState)) dlCancel = true;
        VoskSession s;
        Model m;
        synchronized (this) {
            listenGen++;
            s = session;
            session = null;
            m = model;
            model = null;
            grammarJson = null;
            state = State.IDLE;
            loadingId = null;
        }
        teardownAsync(s, m);
    }

    /** optText＋trim。空即回 null 不發佈。partial 與 final 共用。 */
    private String transcript(String json, String key) {
        String s = optText(json, key);
        if (s != null) {
            s = s.trim();
        }
        if (s == null || s.isEmpty()) return null;
        return s;
    }

    private static String optText(String json, String key) {
        if (json == null) return null;
        try {
            String s = new JSONObject(json).optString(key, "");
            return s == null ? null : s.trim();
        } catch (Exception e) {
            return null;
        }
    }

    private static String escape(String s) {
        return JsonUtil.esc(s);
    }

    // -- 模型下載＋自動 unzip -------------------------------------------------
    // 前端流程：實驗 tab 下載卡 → vosk/catalog 列出全部可下載（已下載不顯示）→
    // vosk/download?model=<id> 起背景 thread → 前端 poll vosk/download_status
    // （或聽 vosk_download event）顯示進度 → done 後自動 refresh＋load
    // （這裡順便 auto-load，省一 round trip）。

    /** modelId→{modelId,url}。不在 catalog 就回 null（由上層轉做 400）。 */
    public static String[] downloadTarget(String modelId) {
        if (modelId == null) return null;
        for (String[] e : DL_CATALOG) {
            if (e[0].equals(modelId)) return new String[]{e[0], DL_BASE + e[0] + ".zip"};
        }
        return null;
    }

    public static boolean isDownloadable(String modelId) {
        return downloadTarget(modelId) != null;
    }

    /** 實驗 tab 下載卡用：全部可下載＋已下載旗＋對話旗。
     *  dialogue＝有對認 matcher、可對話（十語；與 SemanticCenter 規則一致，
     *  未有 matcher 的語言一律 false）。純檔案 IO＋常數判斷，哪條 thread call 都得。 */
    public static String catalogJson() {
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"catalog\":[");
        boolean first = true;
        for (String[] e : DL_CATALOG) {
            if (!first) sb.append(',');
            first = false;
            String id = e[0];
            String ml = langOfModelId(id);
            sb.append("{\"id\":\"").append(escape(id)).append('"');
            sb.append(",\"lang\":\"").append(escape(guessLang(id))).append('"');
            sb.append(",\"langEn\":\"").append(escape(guessLangEn(id))).append('"');
            sb.append(",\"sizeMb\":").append(e[1]);
            sb.append(",\"downloaded\":").append(findModelDir(id) != null);
            sb.append(",\"dialogue\":").append("zh".equals(ml) || "en".equals(ml) || "es".equals(ml) || "fr".equals(ml) || "ja".equals(ml)
                    || "de".equals(ml) || "it".equals(ml) || "pt".equals(ml) || "ko".equals(ml) || "ru".equals(ml));
            sb.append('}');
        }
        return sb.append("]}").toString();
    }

    /** 下載根＝sdcard 的 VOSK/（與掃描一致，unzip 完即見到 model 目錄）。 */
    private static File downloadRoot() {
        File dir = new File(storageRoot(), MODEL_DIR);
        dir.mkdirs();
        return dir;
    }

    private static File storageRoot() {
        File ext = null;
        try {
            ext = Environment.getExternalStorageDirectory();
        } catch (Throwable ignore) {
        }
        if (ext != null) {
            try {
                if (ext.exists() ? ext.canWrite() : ext.mkdirs()) return ext;
                // exists 但不肯定寫得入也照樣嘗試（舊機 canWrite 誤報），寫不入後面會再錯。
                return ext;
            } catch (Throwable ignore) {
            }
        }
        return new File("/mnt/internal_sd");
    }

    /** 開始下載＋unzip。modelId 必須在 catalog（見 downloadTarget）。
     *  return null＝已開始，否則即時錯誤字串。 */
    public synchronized String startDownload(String modelId) {
        String[] target = downloadTarget(modelId);
        if (target == null) return "unknown downloadable model: " + modelId;
        if ("downloading".equals(dlState) || "unzipping".equals(dlState)) {
            return "already downloading (" + dlModel + " " + dlProgress + "%)";
        }
        // 單通道：動作包正在下載就不開得（見 DownloadGate，實驗 tab 資源下載卡）。
        if (!DownloadGate.tryAcquire("vosk", modelId)) {
            return "another download in progress (" + DownloadGate.describe() + ")";
        }
        final String url = target[1];
        // 已有就不要重落（scan 與 loadModel 共用判定：見 isModelDir）。
        // 狀態順手撥 done——之前失敗殘留的 error 訊息不用再留。
        if (findModelDir(modelId) != null) {
            dlModel = modelId;
            dlLang = guessLang(modelId);
            dlBytes = 0;
            dlTotal = 0;
            setDl("done", 100, null);
            publishDl();
            return "already exists: " + modelId;
        }
        dlState = "downloading";
        dlLang = guessLang(modelId);
        dlModel = modelId;
        dlProgress = 0;
        dlBytes = 0;
        dlTotal = -1;
        dlError = null;
        dlCancel = false;
        publishDl();
        dlThread = new Thread(new Runnable() {
            @Override
            public void run() {
                runDownload(url, modelId);
            }
        }, "VoskDownload");
        dlThread.start();
        return null;
    }

    public synchronized String cancelDownload() {
        if (!"downloading".equals(dlState) && !"unzipping".equals(dlState)) {
            return "not downloading";
        }
        dlCancel = true;
        return null;
    }

    /** download_status endpoint 用（透傳 JSON，不經 ApiResponse 包多層）。 */
    public String downloadStatusJson() {
        String st;
        String lang;
        String mid;
        int prog;
        long bytes;
        long total;
        String err;
        synchronized (this) {
            st = dlState;
            lang = dlLang;
            mid = dlModel;
            prog = dlProgress;
            bytes = dlBytes;
            total = dlTotal;
            err = dlError;
        }
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"state\":\"");
        sb.append(escape(st)).append('"');
        sb.append(",\"lang\":").append(lang == null ? "null" : "\"" + escape(lang) + "\"");
        sb.append(",\"model\":").append(mid == null ? "null" : "\"" + escape(mid) + "\"");
        sb.append(",\"progress\":").append(prog);
        sb.append(",\"bytes\":").append(bytes);
        sb.append(",\"total\":").append(total);
        if (err != null) sb.append(",\"message\":\"").append(escape(err)).append('"');
        sb.append('}');
        return sb.toString();
    }

    private void publishDl() {
        String st;
        String lang;
        String mid;
        int prog;
        String err;
        synchronized (this) {
            st = dlState;
            lang = dlLang;
            mid = dlModel;
            prog = dlProgress;
            err = dlError;
        }
        StringBuilder sb = new StringBuilder("{\"state\":\"");
        sb.append(escape(st)).append('"');
        sb.append(",\"lang\":").append(lang == null ? "null" : "\"" + escape(lang) + "\"");
        sb.append(",\"model\":").append(mid == null ? "null" : "\"" + escape(mid) + "\"");
        sb.append(",\"progress\":").append(prog);
        if (err != null) sb.append(",\"message\":\"").append(escape(err)).append('"');
        sb.append('}');
        try {
            EventBus.get().publish("vosk_download", sb.toString());
        } catch (Throwable ignore) {
        }
    }

    private void setDl(String st, int prog, String err) {
        synchronized (this) {
            dlState = st;
            dlProgress = prog;
            dlError = err;
        }
        publishDl();
    }

    private void runDownload(String urlStr, String modelId) {
        File root = downloadRoot();
        File zipTmp = new File(root, modelId + ".zip.tmp");
        File zipDone = new File(root, modelId + ".zip");
        java.util.Set<String> beforeDl = new java.util.HashSet<>();
        try {
            try {
                root.mkdirs();
            } catch (Throwable ignore) {
            }
            // 快照：之後新增的頂層目錄都是今次 unzip 落的，失敗／取消即清除，
            // 免每次重試都在 sdcard 留下一份垃圾。
            beforeDl = listDirNames(root);
            // --- 下載 ---
            java.net.HttpURLConnection conn = null;
            java.io.InputStream in = null;
            java.io.OutputStream out = null;
            try {
                // 嚴格 TLS＋redirect 白名單（見 SecureDownload）；失敗直接拋 IOException。
                conn = SecureDownload.open(urlStr, SecureDownload.VOSK_HOSTS, 15000, 30000, "OpenAlpha2");
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new java.io.IOException("HTTP " + code);
                }
                // 用 int 版 getContentLength（API 1 已有）：model zip ~50MB 遠細過 2GB；
                // getContentLengthLong 要 API 24+，這個 APK 要行 API 21/22（見 manifest），
                // 直接 call 會拋 NoSuchMethodError（與 vosk 熔斷保 API 19 同一類）。
                long total = -1;
                try {
                    total = conn.getContentLength();
                } catch (Throwable ignore) {
                }
                synchronized (this) {
                    dlTotal = total;
                }
                in = conn.getInputStream();
                out = new java.io.FileOutputStream(zipTmp);
                byte[] buf = new byte[32768];
                long got = 0;
                int n;
                long lastPub = 0;
                while ((n = in.read(buf)) != -1) {
                    synchronized (this) {
                        if (dlCancel) throw new java.io.IOException("cancelled");
                    }
                    out.write(buf, 0, n);
                    got += n;
                    synchronized (this) {
                        dlBytes = got;
                        if (total > 0) dlProgress = (int) Math.min(100, got * 100 / total);
                    }
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (now - lastPub > 500) {
                        lastPub = now;
                        publishDl();
                    }
                }
                // 中途斷線讀到 EOF 唔一定拋例外。ZipInputStream 唔需要 central directory，zip 剛好喺 entry
                // 邊界被截斷會靜靜解出一部分檔案，而 am/final.mdl 在內就會通過下面嘅驗收，得到載入時先壞嘅殘缺模型。
                // 長度已知（<2GB 時 getContentLength 有值）就必須吻合。
                if (total > 0 && got != total) {
                    throw new java.io.IOException("incomplete download (" + got + "/" + total + " bytes)");
                }
                try {
                    out.flush();
                } catch (Throwable ignore) {
                }
            } finally {
                try {
                    if (in != null) in.close();
                } catch (Throwable ignore) {
                }
                try {
                    if (out != null) out.close();
                } catch (Throwable ignore) {
                }
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignore) {
                    }
                }
            }
            synchronized (this) {
                if (dlCancel) throw new java.io.IOException("cancelled");
            }
            // --- unzip（自己解，不依賴系統 unzip binary）---
            setDl("unzipping", 100, null);
            try {
                zipTmp.renameTo(zipDone);
            } catch (Throwable ignore) {
            }
            File src = zipDone.exists() ? zipDone : zipTmp;
            unzipToRoot(src, root);
            try {
                src.delete();
            } catch (Throwable ignore) {
            }
            try {
                if (zipTmp.exists()) zipTmp.delete();
            } catch (Throwable ignore) {
            }
            // 驗收：解完要有模型目錄才算數（標準 am/final.mdl 或官方扁平包
            // 頂層 final.mdl，見 isModelDir）。不收貨就連 zip 帶今次新增目錄
            // 一起清除——舊的 model 目錄（快照之前已存在）一律不碰。
            if (findModelDir(modelId) == null) {
                cleanupNewDirs(root, beforeDl);
                try {
                    src.delete();
                } catch (Throwable ignore) {
                }
                throw new java.io.IOException("unzip ok but model not found: " + modelId
                        + " (need am/final.mdl or top-level final.mdl)");
            }
            setDl("done", 100, null);
            DownloadGate.release("vosk");
            Log.i(TAG, "model downloaded+unzipped: " + modelId);
            // 順手自動載入（省前端一 round trip；失敗不當下載失敗，狀態照 done）。
            // 使用者正在聽就讓路——loadModel 會停 mic 斷 session，等使用者自己切過去。
            boolean listeningNow;
            synchronized (this) {
                listeningNow = state == State.LISTENING;
            }
            if (listeningNow) {
                Log.i(TAG, "skip auto-load after download (user listening): " + modelId);
            } else {
                try {
                    String err = loadModel(modelId);
                    if (err != null) Log.w(TAG, "auto-load after download failed: " + err);
                } catch (Throwable e) {
                    Log.w(TAG, "auto-load after download threw", e);
                }
            }
        } catch (Throwable e) {
            boolean cancelled;
            synchronized (this) {
                cancelled = dlCancel;
            }
            String msg = String.valueOf(e.getMessage());
            Log.w(TAG, "download failed: " + modelId + ": " + msg, e);
            try {
                zipTmp.delete();
            } catch (Throwable ignore) {
            }
            // 失敗／取消都清場：刪走今次 unzip 新增的目錄（zip 損壞／中途取消
            // 留下的半包），快照之前已存在的目錄一律不碰。
            cleanupNewDirs(root, beforeDl);
            DownloadGate.release("vosk");
            if (cancelled || "cancelled".equalsIgnoreCase(msg)) {
                setDl("cancelled", dlProgress, "cancelled");
            } else {
                setDl("error", dlProgress, msg);
            }
        }
    }

    /** 列出 root 下頂層目錄（canonical path 集，下載前快照用）。 */
    private static java.util.Set<String> listDirNames(File root) {
        java.util.Set<String> s = new java.util.HashSet<>();
        File[] fs;
        try {
            fs = root.listFiles();
        } catch (Throwable t) {
            return s;
        }
        if (fs == null) return s;
        for (File f : fs) {
            try {
                if (f.isDirectory()) s.add(f.getCanonicalPath());
            } catch (Throwable ignore) {
            }
        }
        return s;
    }

    /** 刪走不在快照內的頂層目錄（今次 unzip 落的；使用者舊檔一律不碰）。 */
    private static void cleanupNewDirs(File root, java.util.Set<String> before) {
        File[] fs;
        try {
            fs = root.listFiles();
        } catch (Throwable t) {
            return;
        }
        if (fs == null) return;
        for (File f : fs) {
            try {
                if (f.isDirectory() && !before.contains(f.getCanonicalPath())) {
                    deleteRecursive(f);
                }
            } catch (Throwable ignore) {
            }
        }
    }

    private static void deleteRecursive(File f) {
        File[] fs;
        try {
            fs = f.listFiles();
        } catch (Throwable t) {
            fs = null;
        }
        if (fs != null) {
            for (File c : fs) {
                try {
                    if (c.isDirectory()) deleteRecursive(c);
                    else c.delete();
                } catch (Throwable ignore) {
                }
            }
        }
        try {
            f.delete();
        } catch (Throwable ignore) {
        }
    }

    /**
     * zip-slip safe＋壓縮炸彈／磁碟保護，見 SafeUnzip（entry 數／單檔／總量上限、可用空間保留量）。
     * 超限或失敗會拋 IOException，由 runDownload 的 catch 走 cleanupNewDirs 清場。
     */
    private void unzipToRoot(File zip, File root) throws java.io.IOException {
        SafeUnzip.extract(zip, root, SafeUnzip.VOSK, new SafeUnzip.Cancel() {
            @Override
            public boolean isCancelled() {
                synchronized (VoskController.this) {
                    return dlCancel;
                }
            }
        });
    }
}
