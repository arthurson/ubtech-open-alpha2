package com.open.alpha2;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 本地離線對話（llama.cpp GGUF，純 CPU）控制器。
 *
 * <p>支援 SmolLM2-360M-Instruct-Q4_K_M-GGUF（預設 catalog 項目）以及任何放喺
 * sdcard 嘅 .gguf 模型。模型唔跟 App：掃描 sdcard 頂層檔案／目錄（最多兩層，
 * 避開 Android 同媒體目錄），找到 .gguf 就列出。一次只駐留一個模型；所有
 * native 呼叫（load／generate／unload）經 opLock 序列化，state 讀寫好輕。
 *
 * <p>模型下載（實驗 tab 資源下載卡）：固定 HuggingFace URL＋寫死 SHA-256，
 * 走嚴格 TLS（SecureDownload）＋ DownloadGate 單通道（同 Vosk／動作包／Google TTS
 * 互斥），落完自動 load。
 *
 * <p>語音對話接駁：SemanticCenter 本地意圖全部唔中（fallback）時，如果
 * 「本地 AI 回覆」開關開＋模型 ready，就用 GGUF 生成回覆代替罐頭 fallback 句。
 * 設定記 SharedPreferences（預設開；未載入模型時完全唔影響原本行為）。
 */
public final class LocalLlmController {
    private static final String TAG = "LocalLlmController";

    private static final String PREFS_NAME = "robotpanel";
    private static final String PREF_CHAT_ENABLED = "llm_chat_enabled";

    /** 推薦模型（catalog 第一個項目；其他支援模型見 CATALOG）。 */
    public static final String RECOMMENDED_ID = "SmolLM2-360M-Instruct-Q4_K_M";
    public static final String RECOMMENDED_REPO = "SmolLM2-360M-Instruct-Q4_K_M-GGUF";
    /** 相容舊 field：推薦模型固定 URL／SHA-256／下載位置。 */
    static final String DOWNLOAD_URL =
            "https://huggingface.co/bartowski/SmolLM2-360M-Instruct-GGUF/resolve/"
            + "7be6f65f1db715fe5dc5a4634c0d459b4eed42ec/SmolLM2-360M-Instruct-Q4_K_M.gguf";
    static final String DOWNLOAD_SHA256 =
            "2fa3f013dcdd7b99f9b237717fa0b12d75bbb89984cc1274be1471a465bac9c2";
    static final long DOWNLOAD_SIZE_BYTES = 270590880L;
    static final String DOWNLOAD_DIR = "SmolLM2-360M-Instruct-GGUF";
    static final String DOWNLOAD_FILE = "SmolLM2-360M-Instruct-Q4_K_M.gguf";

    /** 固定下載 catalog：全部 URL commit-pinned＋SHA-256 驗證，唔接受任意 URL。 */
    static final CatalogModel[] CATALOG = new CatalogModel[] {
        new CatalogModel(
                RECOMMENDED_ID,
                RECOMMENDED_REPO,
                "bartowski/SmolLM2-360M-Instruct-GGUF",
                DOWNLOAD_DIR,
                DOWNLOAD_FILE,
                DOWNLOAD_URL,
                DOWNLOAD_SHA256,
                DOWNLOAD_SIZE_BYTES,
                "en",
                "Apache-2.0"),
        new CatalogModel(
                "qwen2.5-0.5b-instruct-q4_k_m",
                "Qwen2.5-0.5B-Instruct-Q4_K_M-GGUF",
                "Qwen/Qwen2.5-0.5B-Instruct-GGUF",
                "Qwen2.5-0.5B-Instruct-GGUF",
                "qwen2.5-0.5b-instruct-q4_k_m.gguf",
                "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/"
                + "9217f5db79a29953eb74d5343926648285ec7e67/qwen2.5-0.5b-instruct-q4_k_m.gguf",
                "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db",
                491400032L,
                "zh/en/multi",
                "Apache-2.0"),
        new CatalogModel(
                "MNN-Pocket-0.3B-Instruct-Q4_1",
                "MNN-Pocket-0.3B-Instruct-Q4_1-GGUF",
                "taobao-mnn/MNN-Pocket-0.3B-GGUF",
                "MNN-Pocket-0.3B-GGUF",
                "MNN-Pocket-0.3B-Instruct-Q4_1.gguf",
                "https://huggingface.co/taobao-mnn/MNN-Pocket-0.3B-GGUF/resolve/"
                + "791b7e92fa790a5ca5bbd7604feb1ce1d2429d14/MNN-Pocket-0.3B-Instruct-Q4_1.gguf",
                "a281c127e388b16537fd3f5d31ab32d3f87739e6dc514ac1093c80d9eac8d097",
                191896672L,
                "zh/en",
                "Apache-2.0"),
    };

    /** n_ctx：2048 夠一輪語音閒聊＋系統提示，KV cache 唔會太大食。 */
    public static final int DEFAULT_N_CTX = 2048;
    public static final String DEFAULT_SYSTEM_PROMPT =
            "You are Alpha2, a friendly little robot assistant. "
            + "Reply briefly in one or two sentences, in the same language as the user. "
            + "Be cheerful and helpful.";

    private static final boolean NATIVE_AVAILABLE;
    static {
        boolean ok = false;
        try {
            System.loadLibrary("alpha2llama");
            ok = true;
        } catch (Throwable t) {
            Log.w(TAG, "alpha2llama native library unavailable", t);
        }
        NATIVE_AVAILABLE = ok;
    }

    private static native String nativeLoad(String path, int nCtx, int nThreads);
    private static native void nativeUnload();
    private static native void nativeCancel();
    private static native String nativeGenerate(String system, String user, int maxTokens,
            float temperature, float topP, int topK, float repeatPenalty);
    private static native String nativeLastError();
    private static native String nativeLastStats();

    public enum State { IDLE, LOADING, READY, ERROR }

    /** 固定下載 catalog 項目（HuggingFace commit-pinned URL＋SHA-256）。 */
    public static final class CatalogModel {
        public final String id;
        public final String name;
        public final String repo;
        public final String dir;
        public final String fileName;
        public final String url;
        public final String sha256;
        public final long sizeBytes;
        public final int sizeMb;
        public final String languages;
        public final String license;

        CatalogModel(String id, String name, String repo, String dir, String fileName,
                String url, String sha256, long sizeBytes, String languages, String license) {
            this.id = id;
            this.name = name;
            this.repo = repo;
            this.dir = dir;
            this.fileName = fileName;
            this.url = url;
            this.sha256 = sha256;
            this.sizeBytes = sizeBytes;
            this.sizeMb = (int) ((sizeBytes + 1048575L) / 1048576L);
            this.languages = languages;
            this.license = license;
        }
    }

    /** 這次生成嘅 token／速度統計（native 回傳 JSON 解析）。 */
    public static final class GenStats {
        public final int promptTokens;
        public final int tokens;
        public final long promptMs;
        public final long generateMs;
        public final long elapsedMs;
        public final double tokensPerSec;

        GenStats(int promptTokens, int tokens, long promptMs, long generateMs,
                long elapsedMs, double tokensPerSec) {
            this.promptTokens = promptTokens;
            this.tokens = tokens;
            this.promptMs = promptMs;
            this.generateMs = generateMs;
            this.elapsedMs = elapsedMs;
            this.tokensPerSec = tokensPerSec;
        }

        public String toJson() {
            return "{\"promptTokens\":" + promptTokens
                    + ",\"tokens\":" + tokens
                    + ",\"promptMs\":" + promptMs
                    + ",\"generateMs\":" + generateMs
                    + ",\"elapsedMs\":" + elapsedMs
                    + ",\"tokensPerSec\":" + String.format(Locale.US, "%.2f", tokensPerSec)
                    + "}";
        }
    }

    /** 掃描到的一個 GGUF 模型。 */
    public static final class LlmModelInfo {
        public final String id;       // 檔名去 .gguf（例：SmolLM2-360M-Instruct-Q4_K_M）
        public final String fileName; // 完整檔名
        public final String path;     // canonical path
        public final long sizeBytes;

        LlmModelInfo(String id, String fileName, String path, long sizeBytes) {
            this.id = id;
            this.fileName = fileName;
            this.path = path;
            this.sizeBytes = sizeBytes;
        }
    }

    /** generate 結果（reply 或 error 其中一個非 null；stats 只在成功時有）。 */
    public static final class GenerateResult {
        public final String reply;
        public final String error;
        public final GenStats stats;

        GenerateResult(String reply, String error) {
            this(reply, error, null);
        }

        GenerateResult(String reply, String error, GenStats stats) {
            this.reply = reply;
            this.error = error;
            this.stats = stats;
        }

        public boolean ok() {
            return error == null;
        }
    }

    private final Context appContext;
    private final Object opLock = new Object();

    private volatile State state = State.IDLE;
    private volatile String modelId;
    private volatile String modelPath;
    private volatile String loadingId;
    private volatile String lastError;
    private volatile boolean generating;
    private int loadSeq;

    // 下載狀態機（同 VoskController 下載那套獨立，唔影響 load/generate state）。
    private volatile String dlState = "idle";
    private volatile String dlModel;
    private volatile String dlFile;
    private volatile int dlProgress = -1;
    private volatile long dlBytes = 0;
    private volatile long dlTotal = -1;
    private volatile String dlError;
    private volatile boolean dlCancel = false;
    private Thread dlThread;

    public LocalLlmController(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public static boolean isNativeAvailable() {
        return NATIVE_AVAILABLE;
    }

    // -- 掃描 ---------------------------------------------------------------

    private static String normalizeKey(String s) {
        if (s == null) return "";
        String k = s.trim().toLowerCase(Locale.US);
        if (k.endsWith(".gguf")) k = k.substring(0, k.length() - 5);
        if (k.endsWith("-gguf")) k = k.substring(0, k.length() - 5);
        return k;
    }

    private static long jsonLongField(String json, String key, long def) {
        if (json == null) return def;
        String token = "\"" + key + "\":";
        int i = json.indexOf(token);
        if (i < 0) return def;
        int start = i + token.length();
        int end = start;
        while (end < json.length()) {
            char c = json.charAt(end);
            if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                end++;
            } else {
                break;
            }
        }
        if (end <= start) return def;
        try {
            if (key.endsWith("sPerSec")) {
                return (long) Double.parseDouble(json.substring(start, end));
            }
            return Long.parseLong(json.substring(start, end));
        } catch (Throwable ignore) {
            return def;
        }
    }

    private static double jsonDoubleField(String json, String key, double def) {
        if (json == null) return def;
        String token = "\"" + key + "\":";
        int i = json.indexOf(token);
        if (i < 0) return def;
        int start = i + token.length();
        int end = start;
        while (end < json.length()) {
            char c = json.charAt(end);
            if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                end++;
            } else {
                break;
            }
        }
        if (end <= start) return def;
        try {
            return Double.parseDouble(json.substring(start, end));
        } catch (Throwable ignore) {
            return def;
        }
    }

    private static GenStats parseStats(String json) {
        int promptTokens = (int) jsonLongField(json, "promptTokens", 0);
        int tokens = (int) jsonLongField(json, "tokens", 0);
        long promptMs = jsonLongField(json, "promptMs", 0);
        long generateMs = jsonLongField(json, "generateMs", 0);
        long elapsedMs = jsonLongField(json, "elapsedMs", promptMs + generateMs);
        double tps = jsonDoubleField(json, "tokensPerSec", 0.0);
        return new GenStats(promptTokens, tokens, promptMs, generateMs, elapsedMs, tps);
    }

    private static boolean isGgufFile(File f) {
        return f != null && f.isFile()
                && f.getName().toLowerCase(Locale.US).endsWith(".gguf");
    }

    private static Set<String> scanRoots() {
        Set<String> roots = new LinkedHashSet<>();
        try {
            File ext = Environment.getExternalStorageDirectory();
            if (ext != null) roots.add(ext.getCanonicalPath());
        } catch (Exception ignore) {
        }
        roots.add("/mnt/internal_sd");
        return roots;
    }

    private static boolean skipDir(String name) {
        if (name == null) return true;
        String n = name.toLowerCase(Locale.US);
        if (n.startsWith(".")) return true;
        return n.equals("android") || n.equals("dcim") || n.equals("pictures")
                || n.equals("music") || n.equals("movies") || n.equals("actions")
                || n.equals("actions-backup") || n.equals("actions-tmp")
                || n.equals("policies");
    }

    private static void collectGgufs(File dir, int depth, List<LlmModelInfo> out, Set<String> seen) {
        File[] fs;
        try {
            fs = dir.listFiles();
        } catch (Throwable t) {
            return;
        }
        if (fs == null) return;
        for (File f : fs) {
            try {
                if (f.isFile()) {
                    if (!isGgufFile(f)) continue;
                    String canon;
                    try {
                        canon = f.getCanonicalPath();
                    } catch (Exception e) {
                        canon = f.getAbsolutePath();
                    }
                    if (!seen.add(canon)) continue;
                    String fn = f.getName();
                    String id = fn.substring(0, fn.length() - 5);
                    out.add(new LlmModelInfo(id, fn, canon, f.length()));
                } else if (f.isDirectory() && depth > 0 && !skipDir(f.getName())) {
                    collectGgufs(f, depth - 1, out, seen);
                }
            } catch (Throwable ignore) {
            }
        }
    }

    /** 掃 sdcard 搵 .gguf（頂層檔案／目錄，最多兩層）。純檔案 IO，唔碰 native。 */
    public static List<LlmModelInfo> scanModels() {
        List<LlmModelInfo> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String root : scanRoots()) {
            File rf = new File(root);
            if (!rf.isDirectory()) continue;
            // 頂層檔案 + 每個頂層目錄入面（最多兩層；skipDir 避開媒體／Android）。
            collectGgufs(rf, 2, out, seen);
        }
        Collections.sort(out, new Comparator<LlmModelInfo>() {
            @Override
            public int compare(LlmModelInfo a, LlmModelInfo b) {
                boolean ra = normalizeKey(RECOMMENDED_ID).equals(normalizeKey(a.id));
                boolean rb = normalizeKey(RECOMMENDED_ID).equals(normalizeKey(b.id));
                if (ra != rb) return ra ? -1 : 1;
                int c = a.id.compareToIgnoreCase(b.id);
                return c != 0 ? c : a.path.compareToIgnoreCase(b.path);
            }
        });
        return out;
    }

    public static LlmModelInfo findModel(String id) {
        if (id == null || id.trim().isEmpty()) return null;
        String want = normalizeKey(id);
        for (LlmModelInfo m : scanModels()) {
            if (normalizeKey(m.id).equals(want) || normalizeKey(m.fileName).equals(want)) {
                return m;
            }
        }
        return null;
    }

    // -- 狀態 ---------------------------------------------------------------

    public State getState() { return state; }
    public String getModelId() { return modelId; }
    public String getModelPath() { return modelPath; }
    public String getLoadingId() { return loadingId; }
    public String getLastError() { return lastError; }
    public boolean isGenerating() { return generating; }
    public boolean isReady() { return state == State.READY && modelPath != null; }

    private void publishState() {
        String body = "{\"state\":\"" + state.name().toLowerCase(Locale.US) + "\""
                + ",\"model\":" + (modelId == null ? "null" : JsonUtil.quote(modelId))
                + ",\"loading\":" + (loadingId == null ? "null" : JsonUtil.quote(loadingId))
                + ",\"generating\":" + generating
                + (lastError == null ? "" : ",\"message\":" + JsonUtil.quote(lastError))
                + "}";
        try {
            EventBus.get().publish("llm_state", body);
        } catch (Throwable ignore) {
        }
    }

    // -- 載入／卸載 ---------------------------------------------------------

    /** 開始背景載入模型。return null＝已開始／已載入，否則即時錯誤字串。 */
    public String loadModel(String id) {
        LlmModelInfo info = findModel(id);
        if (info == null) return "model not found: " + id + " (put a .gguf on sdcard)";
        if (!NATIVE_AVAILABLE) return "local LLM native library unavailable on this device";
        int seq;
        synchronized (this) {
            if (state == State.LOADING) {
                return "already loading (" + loadingId + ")";
            }
            if (generating) return "generation in progress";
            if (state == State.READY && info.id.equals(modelId)) return null;
            state = State.LOADING;
            loadingId = info.id;
            lastError = null;
            modelId = null;
            modelPath = null;
            seq = ++loadSeq;
        }
        publishState();
        final String tid = info.id;
        final String tpath = info.path;
        final int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
        new Thread(new Runnable() {
            @Override
            public void run() {
                synchronized (opLock) {
                    if (!isLoadCurrent(seq)) return;
                    // 舊 session 未釋放先釋放（loadModel 切換模型時）。
                    nativeCancel();
                    nativeUnload();
                    if (!isLoadCurrent(seq)) return;
                    String err = nativeLoad(tpath, DEFAULT_N_CTX, threads);
                    synchronized (LocalLlmController.this) {
                        if (!isLoadCurrent(seq)) {
                            // 期間被 unload／新 load 取代：唔好留住呢個 session。
                            if (err == null) nativeUnload();
                            return;
                        }
                        loadingId = null;
                        if (err == null) {
                            state = State.READY;
                            modelId = tid;
                            modelPath = tpath;
                            lastError = null;
                        } else {
                            state = State.ERROR;
                            modelId = null;
                            modelPath = null;
                            lastError = err;
                        }
                    }
                    publishState();
                }
            }
        }, "LlmLoad").start();
        return null;
    }

    private synchronized boolean isLoadCurrent(int seq) {
        return loadSeq == seq && state == State.LOADING;
    }

    /** 卸載模型（會等生成中斷；背景載入期間呼叫會作廢嗰次載入）。 */
    public void unload() {
        synchronized (this) {
            loadSeq++;
            state = State.IDLE;
            loadingId = null;
            modelId = null;
            modelPath = null;
            lastError = null;
        }
        if (NATIVE_AVAILABLE) {
            nativeCancel();
            synchronized (opLock) {
                nativeUnload();
            }
        }
        publishState();
    }

    // -- 生成 ---------------------------------------------------------------

    /** 同步生成（HTTP worker／背景 thread 呼叫；一次只准一個生成）。 */
    public GenerateResult generate(String userText, String systemText, int maxTokens,
            float temperature, float topP, int topK, float repeatPenalty) {
        if (!NATIVE_AVAILABLE) {
            return new GenerateResult(null, "local LLM native library unavailable on this device");
        }
        if (userText == null || userText.trim().isEmpty()) {
            return new GenerateResult(null, "empty input");
        }
        synchronized (this) {
            if (state != State.READY || modelPath == null) {
                return new GenerateResult(null, "no local LLM model loaded (call llm/load first)");
            }
            if (generating) {
                return new GenerateResult(null, "local LLM is already generating");
            }
            generating = true;
        }
        publishState();
        try {
            synchronized (opLock) {
                if (state != State.READY || modelPath == null) {
                    return new GenerateResult(null, "local LLM model unloaded");
                }
                String sys = (systemText == null || systemText.trim().isEmpty())
                        ? DEFAULT_SYSTEM_PROMPT : systemText;
                String reply = nativeGenerate(sys, userText.trim(), maxTokens, temperature,
                        topP, topK, repeatPenalty);
                if (reply == null) {
                    String err = nativeLastError();
                    if (err == null || err.isEmpty()) err = "local LLM generation failed";
                    return new GenerateResult(null, err);
                }
                GenStats stats = parseStats(nativeLastStats());
                return new GenerateResult(reply, null, stats);
            }
        } finally {
            synchronized (this) {
                generating = false;
            }
            publishState();
        }
    }

    /** 語音對話 fallback 用（帶 token／速度統計版）：未啟用開關／未 ready 就回 null。 */
    public GenerateResult quickChatReplyResult(String userText) {
        if (!isChatEnabled() || !isReady() || isGenerating()) return null;
        GenerateResult r = generate(userText, DEFAULT_SYSTEM_PROMPT, 48, 0.7f, 0.9f, 40, 1.1f);
        if (!r.ok()) {
            Log.w(TAG, "quickChatReply failed: " + r.error);
            return null;
        }
        String reply = r.reply != null ? r.reply.trim() : "";
        if (reply.isEmpty()) return null;
        return new GenerateResult(reply, null, r.stats);
    }

    /** 語音對話 fallback 用：未啟用開關／未 ready 就回 null，唔 blocking 出錯。 */
    public String quickChatReply(String userText) {
        GenerateResult r = quickChatReplyResult(userText);
        return r != null ? r.reply : null;
    }

    public void cancelGeneration() {
        if (NATIVE_AVAILABLE) nativeCancel();
    }

    // -- 本地 AI 對話開關 ---------------------------------------------------

    private SharedPreferences prefs() {
        return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public boolean isChatEnabled() {
        try {
            return prefs().getBoolean(PREF_CHAT_ENABLED, true);
        } catch (Throwable t) {
            return true;
        }
    }

    public void setChatEnabled(boolean enabled) {
        try {
            prefs().edit().putBoolean(PREF_CHAT_ENABLED, enabled).apply();
        } catch (Throwable ignore) {
        }
    }

    // -- 下載（catalog：SmolLM2 / Qwen2.5 / MNN-Pocket，全部固定 URL＋SHA-256） --

    static CatalogModel findCatalog(String modelId) {
        if (modelId == null) return null;
        String raw = modelId.trim();
        if (raw.isEmpty()) return null;
        String k = normalizeKey(raw);
        for (CatalogModel c : CATALOG) {
            if (normalizeKey(c.id).equals(k)
                    || normalizeKey(c.fileName).equals(k)
                    || c.name.equalsIgnoreCase(raw)
                    || c.repo.equalsIgnoreCase(raw)) {
                return c;
            }
        }
        return null;
    }

    public static boolean isDownloadable(String modelId) {
        return findCatalog(modelId) != null;
    }

    /** 下載根＝sdcard 頂層（同 Vosk／動作包一致）。 */
    private static File downloadRoot() {
        File ext = null;
        try {
            ext = Environment.getExternalStorageDirectory();
        } catch (Throwable ignore) {
        }
        if (ext != null) {
            try {
                if (ext.exists() ? ext.canWrite() : ext.mkdirs()) return ext;
                return ext;
            } catch (Throwable ignore) {
            }
        }
        return new File("/mnt/internal_sd");
    }

    private static File downloadedModelFile(CatalogModel c) {
        return new File(new File(downloadRoot(), c.dir), c.fileName);
    }

    private static boolean isCatalogDownloaded(CatalogModel c, List<LlmModelInfo> scanned) {
        try {
            File f = downloadedModelFile(c);
            if (f.isFile() && f.length() > 0) return true;
        } catch (Throwable ignore) {
        }
        if (scanned != null) {
            String want = normalizeKey(c.id);
            for (LlmModelInfo m : scanned) {
                if (normalizeKey(m.id).equals(want)) return true;
            }
        }
        return false;
    }

    public static String catalogJson() {
        List<LlmModelInfo> scanned = scanModels();
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"catalog\":[");
        boolean first = true;
        for (CatalogModel c : CATALOG) {
            if (!first) sb.append(',');
            first = false;
            boolean downloaded = isCatalogDownloaded(c, scanned);
            sb.append("{\"id\":").append(JsonUtil.quote(c.id))
                    .append(",\"name\":").append(JsonUtil.quote(c.name))
                    .append(",\"file\":").append(JsonUtil.quote(c.fileName))
                    .append(",\"dir\":").append(JsonUtil.quote(c.dir))
                    .append(",\"repo\":").append(JsonUtil.quote(c.repo))
                    .append(",\"sizeMb\":").append(c.sizeMb)
                    .append(",\"sizeBytes\":").append(c.sizeBytes)
                    .append(",\"languages\":").append(JsonUtil.quote(c.languages))
                    .append(",\"license\":").append(JsonUtil.quote(c.license))
                    .append(",\"downloaded\":").append(downloaded)
                    .append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    /** 開始下載＋自動 load。return null＝已開始，否則即時錯誤字串。 */
    public synchronized String startDownload(String modelId) {
        final CatalogModel c = findCatalog(modelId);
        if (c == null) return "unknown downloadable model: " + modelId;
        if ("downloading".equals(dlState)) {
            return "already downloading (" + dlModel + " " + dlProgress + "%)";
        }
        File target = downloadedModelFile(c);
        if (target.isFile() && target.length() > 0) {
            dlModel = c.id;
            dlFile = c.fileName;
            dlBytes = target.length();
            dlTotal = target.length();
            setDl("done", 100, null);
            return "already exists: " + c.id;
        }
        if (!DownloadGate.tryAcquire("llm", c.name)) {
            return "another download in progress (" + DownloadGate.describe() + ")";
        }
        File root = downloadRoot();
        try {
            long usable = root.getUsableSpace();
            if (usable > 0 && usable < c.sizeBytes + 64L * 1024 * 1024) {
                DownloadGate.release("llm");
                long needMb = (c.sizeBytes + 64L * 1024 * 1024 + 1048575L) / 1048576L;
                return "not enough free space on sdcard (need about " + needMb + "MB)";
            }
        } catch (Throwable ignore) {
        }
        dlState = "downloading";
        dlModel = c.id;
        dlFile = c.fileName;
        dlProgress = 0;
        dlBytes = 0;
        dlTotal = c.sizeBytes;
        dlError = null;
        dlCancel = false;
        publishDl();
        dlThread = new Thread(new Runnable() {
            @Override
            public void run() {
                runDownload(c);
            }
        }, "LlmDownload");
        dlThread.start();
        return null;
    }

    public synchronized String cancelDownload() {
        if (!"downloading".equals(dlState)) return "not downloading";
        dlCancel = true;
        return null;
    }

    /** llm/download_status endpoint 用。 */
    public String downloadStatusJson() {
        String st;
        String mid;
        String file;
        int prog;
        long bytes;
        long total;
        String err;
        synchronized (this) {
            st = dlState;
            mid = dlModel;
            file = dlFile;
            prog = dlProgress;
            bytes = dlBytes;
            total = dlTotal;
            err = dlError;
        }
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"state\":\"");
        sb.append(JsonUtil.esc(st)).append('"');
        sb.append(",\"model\":").append(mid == null ? "null" : JsonUtil.quote(mid));
        sb.append(",\"progress\":").append(prog);
        sb.append(",\"bytes\":").append(bytes);
        sb.append(",\"total\":").append(total);
        sb.append(",\"file\":").append(file == null ? "null" : JsonUtil.quote(file));
        if (err != null) sb.append(",\"message\":").append(JsonUtil.quote(err));
        sb.append('}');
        return sb.toString();
    }

    private void publishDl() {
        String st;
        String mid;
        String file;
        int prog;
        String err;
        synchronized (this) {
            st = dlState;
            mid = dlModel;
            file = dlFile;
            prog = dlProgress;
            err = dlError;
        }
        StringBuilder sb = new StringBuilder("{\"state\":\"");
        sb.append(JsonUtil.esc(st)).append('"');
        sb.append(",\"model\":").append(mid == null ? "null" : JsonUtil.quote(mid));
        sb.append(",\"progress\":").append(prog);
        sb.append(",\"file\":").append(file == null ? "null" : JsonUtil.quote(file));
        if (err != null) sb.append(",\"message\":").append(JsonUtil.quote(err));
        sb.append('}');
        try {
            EventBus.get().publish("llm_download", sb.toString());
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

    private void runDownload(final CatalogModel c) {
        File root = downloadRoot();
        File dir = new File(root, c.dir);
        File tmp = new File(dir, c.fileName + ".tmp");
        File done = new File(dir, c.fileName);
        try {
            if (!dir.exists() && !dir.mkdirs()) {
                throw new java.io.IOException("cannot create model directory");
            }
            java.net.HttpURLConnection conn = null;
            java.io.InputStream in = null;
            java.io.OutputStream out = null;
            try {
                conn = SecureDownload.open(c.url, SecureDownload.HUGGINGFACE_HOSTS,
                        15000, 30000, "OpenAlpha2");
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) throw new java.io.IOException("HTTP " + code);
                long total = -1;
                try {
                    total = conn.getContentLength();
                } catch (Throwable ignore) {
                }
                if (total > 0) {
                    synchronized (this) { dlTotal = total; }
                }
                in = conn.getInputStream();
                out = new java.io.FileOutputStream(tmp);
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
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastPub > 500) {
                        lastPub = now;
                        publishDl();
                    }
                }
                if (total > 0 && got != total) {
                    throw new java.io.IOException("incomplete download (" + got + "/" + total + " bytes)");
                }
                try {
                    out.flush();
                } catch (Throwable ignore) {
                }
            } finally {
                try { if (in != null) in.close(); } catch (Throwable ignore) {}
                try { if (out != null) out.close(); } catch (Throwable ignore) {}
                if (conn != null) { try { conn.disconnect(); } catch (Throwable ignore) {} }
            }
            synchronized (this) {
                if (dlCancel) throw new java.io.IOException("cancelled");
            }
            if (tmp.length() != c.sizeBytes) {
                // 長度唔同唔一定壞（mirror 可能更新）——照交 SHA-256 硬驗；呢步只係早啲講清楚。
                Log.i(TAG, "download length " + tmp.length() + " != catalog " + c.sizeBytes);
            }
            DownloadVerify.requireSha256(tmp, c.sha256);
            if (done.exists()) done.delete();
            if (!tmp.renameTo(done)) throw new java.io.IOException("cannot move model into place");
            setDl("done", 100, null);
            DownloadGate.release("llm");
            Log.i(TAG, "local LLM model downloaded: " + done.getAbsolutePath());
            // 落完自動載入（失敗只 log，狀態照 done；用家可手動再按模型鍵）。
            try {
                String err = loadModel(c.id);
                if (err != null) Log.w(TAG, "auto-load after download failed: " + err);
            } catch (Throwable t) {
                Log.w(TAG, "auto-load after download threw", t);
            }
        } catch (Throwable e) {
            boolean cancelled;
            synchronized (this) {
                cancelled = dlCancel;
            }
            String msg = String.valueOf(e.getMessage());
            Log.w(TAG, "model download failed: " + msg, e);
            try { tmp.delete(); } catch (Throwable ignore) {}
            DownloadGate.release("llm");
            if (cancelled || "cancelled".equalsIgnoreCase(msg)) {
                setDl("cancelled", dlProgress, "cancelled");
            } else {
                setDl("error", dlProgress, msg);
            }
        }
    }

    public void shutdown() {
        if ("downloading".equals(dlState)) dlCancel = true;
        loadSeq++;
        if (NATIVE_AVAILABLE) {
            nativeCancel();
            synchronized (opLock) {
                nativeUnload();
            }
        }
        synchronized (this) {
            state = State.IDLE;
            loadingId = null;
            modelId = null;
            modelPath = null;
            generating = false;
        }
    }
}
