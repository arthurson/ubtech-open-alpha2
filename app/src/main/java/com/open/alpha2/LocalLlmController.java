package com.open.alpha2;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 本地離線對話（MNN-LLM，純 CPU）控制器。
 *
 * <p>支援放喺 sdcard 嘅 MNN 模型目錄（內含 config.json、llm.mnn、llm.mnn.weight，
 * 例如 MNN-Pocket-0.3B-MNN、Qwen2.5-0.5B-Instruct-MNN，經 installer 或
 * scripts/fetch_mnn_models.py 裝去 /sdcard/MNN/）。模型唔跟 App：掃描 sdcard
 * 頂層目錄（最多兩層，避開 Android 同媒體目錄），找到就列出。一次只駐留一個
 * 模型；所有 native 呼叫（load／generate／unload）經 opLock 序列化，state
 * 讀寫好輕。
 *
 * <p>語音對話接駁：SemanticCenter 喺本地模型 ready 時，將對話交俾本地模型
 * 生成回覆（未載入模型時完全唔影響原本行為）。輸出 token 上限記
 * SharedPreferences（預設 128，範圍 16–256）。
 */
public final class LocalLlmController {
    private static final String PREFS_NAME = "robotpanel";
    private static final String PREF_THINKING_ENABLED = "llm_thinking_enabled";
    private static final String PREF_MAX_TOKENS = "llm_max_tokens";
    public static final int MIN_MAX_TOKENS = 16;
    public static final int MAX_MAX_TOKENS = 256;
    public static final int DEFAULT_MAX_TOKENS = 64; // 短回覆：快啲講完，記憶亦慢啲滿
    private static final String PREF_COMMAND_DIRECT = "llm_command_direct";
    private static final String PREF_TALK_GESTURE = "llm_talk_gesture";
    private static final String PREF_SYSTEM_PROMPT = "llm_system_prompt";
    /** 自訂角色字數上限：prompt 越長，第一句越慢。 */
    public static final int MAX_SYSTEM_PROMPT_CHARS = 300;
    /** system prompt：prefill 係 CPU 上第一句延遲大頭（每 prompt token 約 30–60ms），
     *  所以刻意壓到短短一句（實測 MNN-Pocket-0.3B 預設 prompt 由 63 減到 37 tokens，
     *  prefill 慳約 1.5 秒）。保留：友善機械人人設、跟用戶語言、簡短、純文字
     *  （PlainTextFilter 亦會再過濾 emoji／markdown，唔使靠 prompt 重複列出）。
     *  HTTP /api/llm/generate 無帶 system 時亦用呢句。 */
    public static final String DEFAULT_SYSTEM_PROMPT =
            "You are Alpha2, a friendly little robot. "
            + "Reply briefly in the user's language, using plain text only.";

    /** 逐段輸出回呼（生成 thread 上跑；唔好喺入面叫 load／unload）。 */
    public interface TokenSink {
        void onToken(String piece);
    }

    public enum State { IDLE, LOADING, READY, ERROR }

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

    /** 掃描到的一個 MNN 模型目錄。 */
    public static final class LlmModelInfo {
        public final String id;          // 目錄名（例：MNN-Pocket-0.3B-MNN）
        public final String displayName; // 介面顯示名（只去掉尾綴 -MNN，例：MNN-Pocket-0.3B）
        public final String fileName;    // 同 id
        public final String path;        // config.json canonical path
        public final long sizeBytes;
        /** 模型 chat template 有 enable_thinking 變數，可以用 Thinking mode 開關控制。 */
        public final boolean supportsThinking;

        LlmModelInfo(String id, String fileName, String path, long sizeBytes,
                boolean supportsThinking) {
            this.id = id;
            this.displayName = displayNameFor(id);
            this.fileName = fileName;
            this.path = path;
            this.sizeBytes = sizeBytes;
            this.supportsThinking = supportsThinking;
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
    private volatile boolean modelSupportsThinking;
    private int loadSeq;

    public LocalLlmController(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public static boolean isNativeAvailable() {
        return MnnLlmNative.AVAILABLE;
    }

    // -- 掃描 ---------------------------------------------------------------

    private static String normalizeKey(String s) {
        if (s == null) return "";
        return s.trim().toLowerCase(Locale.US);
    }

    /** 介面顯示名：只去掉尾綴 -MNN（例 MNN-Pocket-0.3B-MNN → MNN-Pocket-0.3B）。 */
    static String displayNameFor(String id) {
        if (id == null) return "";
        String s = id.trim();
        if (s.toLowerCase(Locale.US).endsWith("-mnn") && s.length() > 4) {
            s = s.substring(0, s.length() - 4).trim();
        }
        return s.isEmpty() ? id : s;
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

    private static void collectModels(File dir, int depth, List<LlmModelInfo> out, Set<String> seen) {
        File[] fs;
        try {
            fs = dir.listFiles();
        } catch (Throwable t) {
            return;
        }
        if (fs == null) return;
        for (File f : fs) {
            try {
                if (!f.isDirectory() || skipDir(f.getName())) continue;
                if (addMnnModel(f, out, seen) || depth <= 0) continue;
                collectModels(f, depth - 1, out, seen);
            } catch (Throwable ignore) {
            }
        }
    }

    /** config.json／llm_config.json 入面 chat template 有冇 enable_thinking 變數。 */
    private static boolean fileMentionsThinking(File f) {
        if (f == null || !f.isFile()) return false;
        long len = f.length();
        if (len <= 0 || len > 2 * 1024 * 1024L) return false;
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] buf = new byte[(int) len];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n <= 0) break;
                off += n;
            }
            if (off <= 0) return false;
            return new String(buf, 0, off, "UTF-8").contains("enable_thinking");
        } catch (Throwable ignore) {
            return false;
        } finally {
            if (in != null) {
                try { in.close(); } catch (Throwable ignore) {}
            }
        }
    }

    private static boolean detectThinkingSupport(File dir) {
        // MNN 嘅 chat template 放喺 jinja.chat_template（config.json 或 llm_config.json）。
        // 只有 template 真係引用 enable_thinking，切換 jinja context 先會有作用。
        return fileMentionsThinking(new File(dir, "config.json"))
                || fileMentionsThinking(new File(dir, "llm_config.json"));
    }

    /** MNN 模型＝一個目錄，有 config.json、llm.mnn、llm.mnn.weight。 */
    private static boolean addMnnModel(File dir, List<LlmModelInfo> out, Set<String> seen)
            throws java.io.IOException {
        File config = new File(dir, "config.json");
        if (!config.isFile() || !new File(dir, "llm.mnn").isFile()
                || !new File(dir, "llm.mnn.weight").isFile()) {
            return false;
        }
        String canon = config.getCanonicalPath();
        if (seen.add(canon)) {
            long size = 0;
            File[] fs = dir.listFiles();
            if (fs != null) {
                for (File f : fs) size += f.length();
            }
            out.add(new LlmModelInfo(dir.getName(), dir.getName(), canon, size,
                    detectThinkingSupport(dir)));
        }
        return true;
    }

    /** 掃 sdcard 搵 MNN 模型目錄（頂層或下一層，避開媒體／Android）。純檔案 IO，唔碰 native。 */
    public static List<LlmModelInfo> scanModels() {
        List<LlmModelInfo> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String root : scanRoots()) {
            File rf = new File(root);
            if (!rf.isDirectory()) continue;
            collectModels(rf, 2, out, seen);
        }
        Collections.sort(out, new Comparator<LlmModelInfo>() {
            @Override
            public int compare(LlmModelInfo a, LlmModelInfo b) {
                int c = a.displayName.compareToIgnoreCase(b.displayName);
                if (c != 0) return c;
                c = a.id.compareToIgnoreCase(b.id);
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

    /** 目前已載入模型嘅 chat template 支唔支援 enable_thinking。 */
    public boolean isThinkingSupported() {
        return state == State.READY && modelSupportsThinking;
    }

    /** 用戶儲存嘅 Thinking mode 偏好（即使目前模型唔支援都保留，切返支援模型時再套用）。 */
    public boolean isThinkingPrefEnabled() {
        try {
            return prefs().getBoolean(PREF_THINKING_ENABLED, false);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 實際生效嘅 Thinking mode：模型要支援，而且用戶開咗。 */
    public boolean isThinkingEnabled() {
        return isThinkingSupported() && isThinkingPrefEnabled();
    }

    public void setThinkingPrefEnabled(boolean enabled) {
        try {
            prefs().edit().putBoolean(PREF_THINKING_ENABLED, enabled).apply();
        } catch (Throwable ignore) {
        }
        publishState();
    }

    private void publishState() {
        String body = "{\"state\":\"" + state.name().toLowerCase(Locale.US) + "\""
                + ",\"model\":" + (modelId == null ? "null" : JsonUtil.quote(modelId))
                + ",\"loading\":" + (loadingId == null ? "null" : JsonUtil.quote(loadingId))
                + ",\"generating\":" + generating
                + ",\"maxTokens\":" + getMaxTokens()
                + ",\"thinkingSupported\":" + isThinkingSupported()
                + ",\"thinkingEnabled\":" + isThinkingEnabled()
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
        if (info == null) return "model not found: " + id + " (put an MNN model folder on sdcard)";
        if (!MnnLlmNative.AVAILABLE) {
            return "local LLM native library unavailable on this device";
        }
        int seq;
        synchronized (this) {
            if (state == State.LOADING) {
                return "already loading (" + loadingId + ")";
            }
            // reload() unload 完嗰陣 generating 可能未清；model 已卸載就照載入。
            if (generating && state == State.READY) return "generation in progress";
            if (state == State.READY && info.id.equals(modelId)) return null;
            state = State.LOADING;
            loadingId = info.id;
            lastError = null;
            modelId = null;
            modelPath = null;
            modelSupportsThinking = false;
            seq = ++loadSeq;
        }
        publishState();
        final String tid = info.id;
        final String tpath = info.path;
        final boolean tsupports = info.supportsThinking;
        final int threads = effectiveThreads();
        new Thread(new Runnable() {
            @Override
            public void run() {
                synchronized (opLock) {
                    if (!isLoadCurrent(seq)) return;
                    // 舊 session 未釋放先釋放（loadModel 切換模型時）。
                    cancelNative();
                    unloadNative();
                    if (!isLoadCurrent(seq)) return;
                    MnnLlmNative.nativeSetHistoryRounds(getHistoryRounds());
                    pushSampling(tid);
                    String err = MnnLlmNative.nativeLoad(tpath, threads, mmapDirFor(tid, tpath));
                    if (err == null) prefs().edit().putString(PREF_LAST_MODEL, tid).apply();
                    // 載入有返結果（冇令 app 死）就解除自動載入保護。
                    prefs().edit().remove(PREF_AUTO_PENDING).commit();
                    synchronized (LocalLlmController.this) {
                        if (!isLoadCurrent(seq)) {
                            // 期間被 unload／新 load 取代：唔好留住呢個 session。
                            if (err == null) unloadNative();
                            return;
                        }
                        loadingId = null;
                        if (err == null) {
                            state = State.READY;
                            modelId = tid;
                            modelPath = tpath;
                            modelSupportsThinking = tsupports;
                            lastError = null;
                        } else {
                            state = State.ERROR;
                            modelId = null;
                            modelPath = null;
                            modelSupportsThinking = false;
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
            modelSupportsThinking = false;
            lastError = null;
        }
        cancelNative();
        synchronized (opLock) {
            unloadNative();
        }
        publishState();
    }

    // -- 生成 ---------------------------------------------------------------

    /** 同步生成（HTTP worker／背景 thread 呼叫；一次只准一個生成）。
     *  呢條公開路徑維持無狀態：每次 native 都 reset，唔保留對話 history。 */
    public GenerateResult generate(String userText, String systemText, int maxTokens,
            float temperature, float topP, int topK, float repeatPenalty) {
        return generate(userText, systemText, maxTokens, temperature, topP, topK,
                repeatPenalty, null);
    }

    public GenerateResult generate(String userText, String systemText, int maxTokens,
            float temperature, float topP, int topK, float repeatPenalty, TokenSink sink) {
        return generateInternal(userText, systemText, maxTokens, temperature, topP, topK,
                repeatPenalty, sink, false);
    }

    /**
     * @param keepHistory true＝語音對話：native 保留最近幾輪 messages，配合 MNN
     *   prompt_cache 重用上一輪 KV（下一輪只 prefill 新 user suffix）。
     *   false＝HTTP／測試生成：stateless，每次 reset。
     */
    private GenerateResult generateInternal(String userText, String systemText, int maxTokens,
            float temperature, float topP, int topK, float repeatPenalty, TokenSink sink,
            boolean keepHistory) {
        if (!isNativeAvailable()) {
            return new GenerateResult(null, "local LLM native library unavailable on this device");
        }
        if (userText == null || userText.trim().isEmpty()) {
            return new GenerateResult(null, "empty input");
        }
        final boolean thinking;
        synchronized (this) {
            if (state != State.READY || modelPath == null) {
                return new GenerateResult(null, "no local LLM model loaded (call llm/load first)");
            }
            if (generating) {
                return new GenerateResult(null, "local LLM is already generating");
            }
            thinking = modelSupportsThinking && isThinkingPrefEnabled();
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
                // 過濾 emoji／icon／markdown，TTS 同氣泡都只收到乾淨文字；
                // 逐 piece 過濾保留 surrogate pair，streaming 唔會切爛 emoji。
                final PlainTextFilter filter = new PlainTextFilter();
                final StringBuilder cleanReply = new StringBuilder();
                final LocalLlmController.TokenSink cleanSink = new LocalLlmController.TokenSink() {
                    @Override
                    public void onToken(String piece) {
                        if (piece == null || piece.isEmpty()) return;
                        String clean = filter.filter(piece);
                        if (clean.isEmpty()) return;
                        cleanReply.append(clean);
                        if (sink != null) sink.onToken(clean);
                    }
                };
                // Thinking mode：只將最終答案交俾 UI／TTS，推理內容留喺背景。
                final ThinkingTextFilter thinkFilter = thinking ? new ThinkingTextFilter() : null;
                final LocalLlmController.TokenSink activeSink = thinkFilter == null
                        ? cleanSink
                        : new LocalLlmController.TokenSink() {
                            @Override
                            public void onToken(String piece) {
                                String visible = thinkFilter.filter(piece);
                                if (visible != null && !visible.isEmpty()) cleanSink.onToken(visible);
                            }
                        };
                // 取樣參數：負數＝用 card／config.json 設定；否則只覆蓋今次生成。
                // thinking flag 會覆寫 chat template context 嘅 enable_thinking
                // （只對支援嘅模型有作用，其他模型 template 會忽略）。
                String reply = MnnLlmNative.nativeGenerate(
                        sys, userText.trim(), maxTokens, thinking, keepHistory,
                        temperature, topP, topK, repeatPenalty, activeSink);
                if (reply == null) {
                    String err = MnnLlmNative.nativeLastError();
                    if (err == null || err.isEmpty()) err = "local LLM generation failed";
                    return new GenerateResult(null, err);
                }
                if (thinkFilter != null) {
                    String tail = thinkFilter.finish(
                            MnnLlmNative.nativeLastPromptOpenedThinking());
                    if (tail != null && !tail.isEmpty()) cleanSink.onToken(tail);
                }
                GenStats stats = parseStats(MnnLlmNative.nativeLastStats());
                String cleanOut;
                if (thinking) {
                    // 唔可以由 raw reply fallback：裡面有被過濾走嘅 reasoning。
                    cleanOut = cleanReply.toString();
                } else {
                    cleanOut = cleanReply.length() > 0 ? cleanReply.toString()
                            : PlainTextFilter.clean(reply);
                }
                return new GenerateResult(cleanOut, null, stats);
            }
        } finally {
            synchronized (this) {
                generating = false;
            }
            publishState();
        }
    }

    /** 語音／對話框用：串流版。輸出 token 上限用 MNN 卡 slider 設定。
     *  走 keepHistory=true：native + MNN prompt_cache 保留最近 4 輪對話，
     *  第二輪起只 prefill 新 user suffix（第一句毋須再等全文 system prompt）。 */
    public GenerateResult chat(String userText, TokenSink sink) {
        int maxTokens = getMaxTokens();
        return generateInternal(userText, getSystemPrompt(), maxTokens, -1f, -1f, -1,
                -1f, sink, true);
    }

    public void cancelGeneration() {
        cancelNative();
    }

    private static void cancelNative() {
        if (MnnLlmNative.AVAILABLE) MnnLlmNative.nativeCancel();
    }

    private static void unloadNative() {
        if (MnnLlmNative.AVAILABLE) MnnLlmNative.nativeUnload();
    }

    // -- 本地 LLM 設定 -----------------------------------------------------

    private SharedPreferences prefs() {
        return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /** 輸出 token 上限（語音對話同 HTTP 生成共用；預設 128，clamp 16–256）。 */
    public int getMaxTokens() {
        try {
            int v = prefs().getInt(PREF_MAX_TOKENS, DEFAULT_MAX_TOKENS);
            return Math.max(MIN_MAX_TOKENS, Math.min(MAX_MAX_TOKENS, v));
        } catch (Throwable t) {
            return DEFAULT_MAX_TOKENS;
        }
    }

    public void setMaxTokens(int maxTokens) {
        int v = Math.max(MIN_MAX_TOKENS, Math.min(MAX_MAX_TOKENS, maxTokens));
        try {
            prefs().edit().putInt(PREF_MAX_TOKENS, v).apply();
        } catch (Throwable ignore) {
        }
        publishState();
    }

    // -- 動作設定／角色／對話記憶 -----------------------------------------

    public boolean isCommandDirectEnabled() {
        return prefs().getBoolean(PREF_COMMAND_DIRECT, true);
    }

    public void setCommandDirectEnabled(boolean enabled) {
        prefs().edit().putBoolean(PREF_COMMAND_DIRECT, enabled).apply();
    }

    public boolean isTalkGestureEnabled() {
        return prefs().getBoolean(PREF_TALK_GESTURE, true);
    }

    public void setTalkGestureEnabled(boolean enabled) {
        prefs().edit().putBoolean(PREF_TALK_GESTURE, enabled).apply();
    }

    /** 實際用緊嘅 system prompt（冇自訂就係預設）。 */
    public String getSystemPrompt() {
        String s = prefs().getString(PREF_SYSTEM_PROMPT, "");
        return s == null || s.isEmpty() ? DEFAULT_SYSTEM_PROMPT : s;
    }

    /** 空白／同預設一樣＝還原預設。下一輪對話 native 見 prompt 唔同會自己清 history。 */
    public void setSystemPrompt(String prompt) {
        String s = prompt == null ? "" : prompt.trim();
        if (s.length() > MAX_SYSTEM_PROMPT_CHARS) s = s.substring(0, MAX_SYSTEM_PROMPT_CHARS);
        if (s.equals(DEFAULT_SYSTEM_PROMPT)) s = "";
        prefs().edit().putString(PREF_SYSTEM_PROMPT, s).apply();
    }

    public static final int DEFAULT_HISTORY_ROUNDS = 0; // 0＝不限
    public static final int MAX_HISTORY_ROUNDS = 8;
    private static final String PREF_HISTORY_ROUNDS = "llm_history_rounds";
    private static final String PREF_AUTO_LOAD = "llm_auto_load";
    private static final String PREF_AUTO_PENDING = "llm_auto_pending";
    private static final String PREF_LAST_MODEL = "llm_last_model";
    private static final String PREF_TEMPERATURE = "llm_temperature:";
    private static final String PREF_REPETITION = "llm_repetition:";

    public int getHistoryRounds() {
        return prefs().getInt(PREF_HISTORY_ROUNDS, DEFAULT_HISTORY_ROUNDS);
    }

    public void setHistoryRounds(int rounds) {
        int v = Math.max(0, Math.min(MAX_HISTORY_ROUNDS, rounds));
        prefs().edit().putInt(PREF_HISTORY_ROUNDS, v).apply();
        if (MnnLlmNative.AVAILABLE) MnnLlmNative.nativeSetHistoryRounds(v);
    }

    /** 每個模型分開記；-1＝跟 config.json。 */
    public float getTemperature(String id) {
        return prefs().getFloat(PREF_TEMPERATURE + id, -1f);
    }

    public float getRepetitionPenalty(String id) {
        return prefs().getFloat(PREF_REPETITION + id, -1f);
    }

    public float getTopP(String id) {
        return prefs().getFloat("llm_top_p:" + id, -1f);
    }

    public int getTopK(String id) {
        return prefs().getInt("llm_top_k:" + id, -1);
    }

    public float getMinP(String id) {
        return prefs().getFloat("llm_min_p:" + id, -1f);
    }

    /** null＝唔改；負數＝還原跟 config.json。下次生成生效。 */
    public void setSampling(String id, Float temperature, Float topP, Float topK,
            Float minP, Float repetition) {
        SharedPreferences.Editor e = prefs().edit();
        if (temperature != null) {
            if (temperature < 0) e.remove(PREF_TEMPERATURE + id);
            else e.putFloat(PREF_TEMPERATURE + id, Math.max(0.1f, Math.min(1.5f, temperature)));
        }
        if (topP != null) {
            if (topP < 0) e.remove("llm_top_p:" + id);
            else e.putFloat("llm_top_p:" + id, Math.max(0.05f, Math.min(1f, topP)));
        }
        if (topK != null) {
            if (topK < 0) e.remove("llm_top_k:" + id);
            else e.putInt("llm_top_k:" + id, Math.max(1, Math.min(100, Math.round(topK))));
        }
        if (minP != null) {
            if (minP < 0) e.remove("llm_min_p:" + id);
            else e.putFloat("llm_min_p:" + id, Math.max(0f, Math.min(0.5f, minP)));
        }
        if (repetition != null) {
            if (repetition < 0) e.remove(PREF_REPETITION + id);
            else e.putFloat(PREF_REPETITION + id, Math.max(1f, Math.min(1.5f, repetition)));
        }
        e.apply();
        if (id.equals(modelId)) pushSampling(id);
    }

    private void pushSampling(String id) {
        MnnLlmNative.nativeSetSampling(getTemperature(id), getTopP(id), getTopK(id),
                getMinP(id), getRepetitionPenalty(id));
    }

    private static final String PREF_THREADS = "llm_threads";
    private static final String PREF_MMAP = "llm_use_mmap";

    public static int maxThreads() {
        return Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors()));
    }

    /** 0＝自動（最多 4）。 */
    public int getThreads() {
        return Math.max(0, Math.min(maxThreads(), prefs().getInt(PREF_THREADS, 0)));
    }

    public void setThreads(int threads) {
        prefs().edit().putInt(PREF_THREADS, threads).apply();
    }

    private int effectiveThreads() {
        int t = getThreads();
        return t > 0 ? t : Math.min(4, maxThreads());
    }

    /** mmap 預設開啟；用家熄過就記住 false。 */
    public boolean isMmapEnabled() {
        return prefs().getBoolean(PREF_MMAP, true);
    }

    public void setMmapEnabled(boolean enabled) {
        prefs().edit().putBoolean(PREF_MMAP, enabled).apply();
        if (!enabled) clearMmapCache();
    }

    private java.io.File mmapRoot() {
        return new java.io.File(appContext.getCacheDir(), "mnn_mmap");
    }

    public void clearMmapCache() {
        deleteTree(mmapRoot());
    }

    private static void deleteTree(java.io.File f) {
        java.io.File[] kids = f.listFiles();
        if (kids != null) {
            for (java.io.File k : kids) deleteTree(k);
        }
        f.delete();
    }

    /**
     * 空字串＝唔用 mmap。目錄名帶權重檔大細同時間，模型更新後唔會食到舊 cache；
     * 只保留目前模型嗰份。空間少過權重兩倍就今次唔用。
     */
    private String mmapDirFor(String id, String configPath) {
        if (!isMmapEnabled()) return "";
        java.io.File weight = new java.io.File(new java.io.File(configPath).getParentFile(),
                "llm.mnn.weight");
        java.io.File dir = new java.io.File(mmapRoot(),
                id.replaceAll("[^A-Za-z0-9._-]", "_") + "-" + weight.length()
                        + "-" + weight.lastModified());
        java.io.File[] old = mmapRoot().listFiles();
        if (old != null) {
            for (java.io.File o : old) {
                if (!o.getName().equals(dir.getName())) deleteTree(o);
            }
        }
        if (!dir.isDirectory() && (!dir.mkdirs()
                || appContext.getCacheDir().getUsableSpace() < weight.length() * 2)) {
            deleteTree(dir);
            return "";
        }
        return dir.getAbsolutePath();
    }

    public String reload() {
        String id = getModelId();
        if (id == null) return null;
        unload();
        return loadModel(id);
    }

    public boolean isAutoLoadEnabled() {
        return prefs().getBoolean(PREF_AUTO_LOAD, true);
    }

    public void setAutoLoadEnabled(boolean enabled) {
        prefs().edit().putBoolean(PREF_AUTO_LOAD, enabled).remove(PREF_AUTO_PENDING).apply();
    }

    /** app 啟動時叫。上次自動載入中途死咗就熄咗個開關，避免不停 crash。 */
    public void autoLoadLastModel() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String id = prefs().getString(PREF_LAST_MODEL, null);
                if (!isAutoLoadEnabled() || id == null) return;
                if (prefs().getBoolean(PREF_AUTO_PENDING, false)) {
                    setAutoLoadEnabled(false);
                    return;
                }
                prefs().edit().putBoolean(PREF_AUTO_PENDING, true).commit();
                if (loadModel(id) != null) prefs().edit().remove(PREF_AUTO_PENDING).apply();
            }
        }, "LlmAutoLoad").start();
    }

    /** 清除語音對話記憶；生成緊就先中斷。 */
    public void clearHistory() {
        if (!MnnLlmNative.AVAILABLE) return;
        cancelNative();
        synchronized (opLock) {
            MnnLlmNative.nativeResetHistory();
        }
    }

    public void shutdown() {
        loadSeq++;
        cancelNative();
        synchronized (opLock) {
            unloadNative();
        }
        synchronized (this) {
            state = State.IDLE;
            loadingId = null;
            modelId = null;
            modelPath = null;
            modelSupportsThinking = false;
            generating = false;
        }
    }
}
