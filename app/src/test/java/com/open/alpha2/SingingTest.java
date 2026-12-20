package com.open.alpha2;

import android.content.Context;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * SingingPlan／SingingCenter 單元測試（零 JUnit 依賴，main() 風格）。
 * 由 scripts/test-youtube-music.py 用 app/src/test/stubs 嘅 TtsCenter stub 編譯執行。
 */
public final class SingingTest {
    private static int passed = 0;
    private static int failed = 0;

    private static void check(boolean ok, String name) {
        if (ok) passed++; else { failed++; System.out.println("FAIL " + name); }
    }

    @SuppressWarnings("unchecked")
    private static Object field(Object o, String name) throws Exception {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }

    private static final class MinimalPrefs implements android.content.SharedPreferences {
        final java.util.Map<String, String> map = new java.util.HashMap<String, String>();
        @Override public java.util.Map<String, ?> getAll() { return map; }
        @Override public String getString(String k, String d) { return map.containsKey(k) ? map.get(k) : d; }
        @Override public Set<String> getStringSet(String k, Set<String> d) { return d; }
        @Override public int getInt(String k, int d) { return d; }
        @Override public long getLong(String k, long d) { return d; }
        @Override public float getFloat(String k, float d) { return d; }
        @Override public boolean getBoolean(String k, boolean d) { return d; }
        @Override public boolean contains(String k) { return map.containsKey(k); }
        @Override public Editor edit() { return new Editor() {
            @Override public Editor putString(String k, String v) { map.put(k, v); return this; }
            @Override public Editor putStringSet(String k, Set<String> v) { return this; }
            @Override public Editor putInt(String k, int v) { return this; }
            @Override public Editor putLong(String k, long v) { return this; }
            @Override public Editor putFloat(String k, float v) { return this; }
            @Override public Editor putBoolean(String k, boolean v) { return this; }
            @Override public Editor remove(String k) { map.remove(k); return this; }
            @Override public Editor clear() { map.clear(); return this; }
            @Override public boolean commit() { return true; }
            @Override public void apply() { }
        }; }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
    }

    private static YouTubeMusicController newYt(AudioCenter audio) {
        Context ctx = new Context();
        ctx.prefs = new MinimalPrefs();
        YouTubeMusicController yt = new YouTubeMusicController(ctx, audio);
        yt.setRegionDetectorForTest(null);
        return yt;
    }

    private static int charCount(SingingPlan plan) {
        int n = 0;
        for (SingingPlan.Line l : plan.lines()) n += l.text.length();
        return n;
    }

    private static void testPlanCleansPlainLyrics() {
        StringBuilder longLine = new StringBuilder();
        for (int i = 0; i < 150; i++) longLine.append("字");
        String plain = "\uFEFF[Verse 1]\n"
                + "(Chorus)\n"
                + "【間奏】\n"
                + "作詞：某人\n"
                + "作曲: 某人\n"
                + "Composed by: Someone\n"
                + "...\n"
                + "  第一句歌詞  \n"
                + "\n"
                + "第二句歌詞\n"
                + longLine + "\n"
                + "最後一句";
        SingingPlan plan = SingingPlan.fromLyrics(plain, "", "seed|artist");
        check(!plan.isEmpty(), "plan plain 非空");
        boolean hasMeta = false;
        for (SingingPlan.Line l : plan.lines()) {
            if (l.text.contains("Verse") || l.text.contains("Chorus") || l.text.contains("間奏")
                    || l.text.contains("作詞") || l.text.contains("作曲") || l.text.contains("Composed")
                    || l.text.contains("...") || l.text.startsWith(" ") || l.text.endsWith(" ")) {
                hasMeta = true;
            }
            if (l.pitch < 0.5f || l.pitch > 2.0f || l.rate < 0.5f || l.rate > 2.0f) {
                hasMeta = true;
            }
        }
        check(!hasMeta, "plan plain 清理 metadata／credits／標點行＋prosody 合法");
        check(plan.lines().get(0).text.equals("第一句歌詞"), "plan plain 第一句去空白");
        check(plan.lines().get(0).pauseBeforeMs == 0, "plan plain 第一句無前停頓");
        boolean foundLongSplit = false;
        for (SingingPlan.Line l : plan.lines()) {
            if (l.text.length() > SingingPlan.MAX_LINE_CHARS) hasMeta = true;
            if (l.text.length() < longLine.length() && longLine.toString().startsWith(l.text)) {
                foundLongSplit = true;
            }
        }
        check(!hasMeta && foundLongSplit, "plan plain 長句拆成 <=120 字");
        boolean stanzaPause = false;
        int secondIdx = -1;
        for (int i = 0; i < plan.lines().size(); i++) {
            if ("第二句歌詞".equals(plan.lines().get(i).text)) {
                secondIdx = i;
                if (plan.lines().get(i).pauseBeforeMs >= 400) stanzaPause = true;
            }
        }
        check(secondIdx > 0 && stanzaPause, "plan plain 空行＝段落停頓");
        SingingPlan again = SingingPlan.fromLyrics(plain, "", "seed|artist");
        boolean same = again.size() == plan.size();
        for (int i = 0; same && i < plan.size(); i++) {
            SingingPlan.Line a = plan.lines().get(i), b = again.lines().get(i);
            same = a.text.equals(b.text) && a.pauseBeforeMs == b.pauseBeforeMs
                    && a.pitch == b.pitch && a.rate == b.rate;
        }
        check(same, "plan deterministic 同一歌詞＋seed 出同一編排");
    }

    private static void testPlanSyncedAndLimits() {
        String lrc = "[ar:Artist]\n[ti:Title]\n"
                + "[00:01.00]第一句\n"
                + "[00:02.50]第二句<00:02.90>尾字\n"
                + "[00:03.00][00:08.00]副歌\n"
                + "[00:05.00]\n"
                + "[00:06.00]...\n"
                + "[00:12.00]重複\n"
                + "[00:12.00]重複\n"
                + "[00:20.00]尾句";
        SingingPlan plan = SingingPlan.fromLyrics("", lrc, "");
        // 第一句／第二句／副歌(3s)／副歌(8s)／重複(12s 只一次)／尾句 = 6
        check(plan.size() == 6, "plan synced 去 metadata／空行／標點／重複 (got " + plan.size() + ")");
        check(!plan.isEmpty() && "第一句".equals(plan.lines().get(0).text), "plan synced 第一句");
        check(plan.size() > 1 && "第二句尾字".equals(plan.lines().get(1).text), "plan synced 剝逐字 tag");
        boolean foundChorus = false;
        for (SingingPlan.Line l : plan.lines()) {
            if ("副歌".equals(l.text) && l.pauseBeforeMs <= 1000) foundChorus = true;
            if (l.pauseBeforeMs > 1000) foundChorus = false;
        }
        check(foundChorus, "plan synced 停頓有上限（唔跟足原曲十幾秒空等）");
        // synced 得一行、plain 齊全 → 用 plain
        SingingPlan fallback = SingingPlan.fromLyrics("一\n二\n三\n四\n", "[00:01.00]一\n", "");
        check(fallback.size() == 4, "plan synced 殘缺退回 plain (got " + fallback.size() + ")");
        // plain 空、synced 得 LRC → 用 synced
        SingingPlan onlyLrc = SingingPlan.fromLyrics("", "[00:01.00]一\n[00:03.00]二\n", "");
        check(onlyLrc.size() == 2, "plan 只有 synced 都唱到");
        // 上限
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 350; i++) many.append("第").append(i).append("句\n");
        SingingPlan capped = SingingPlan.fromLyrics(many.toString(), "", "");
        check(capped.size() == SingingPlan.MAX_LINES, "plan 上限 MAX_LINES (got " + capped.size() + ")");
        StringBuilder wide = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            for (int j = 0; j < 60; j++) wide.append('a');
            wide.append('\n');
        }
        SingingPlan charsCapped = SingingPlan.fromLyrics(wide.toString(), "", "");
        check(charsCapped.size() <= SingingPlan.MAX_LINES
                        && charCount(charsCapped) <= SingingPlan.MAX_CHARS,
                "plan 上限 MAX_CHARS (chars=" + charCount(charsCapped) + ")");
        check(SingingPlan.fromLyrics("...\n[Verse]\n作詞：x\n", "", "").isEmpty(),
                "plan 全 metadata → 空 plan");
    }

    private static void testLanguageDetection() {
        check("zh".equals(SingingPlan.detectLanguageTag("一閃一閃亮晶晶")), "lang 簡體中文 → zh");
        check("zh-TW".equals(SingingPlan.detectLanguageTag("這個我們說愛")), "lang 繁體中文 → zh-TW");
        check("ja".equals(SingingPlan.detectLanguageTag("さくら咲く")), "lang 日文 → ja");
        check("ko".equals(SingingPlan.detectLanguageTag("사랑해")), "lang 韓文 → ko");
        check("ru".equals(SingingPlan.detectLanguageTag("Привет мир")), "lang 俄文 → ru");
        check("en".equals(SingingPlan.detectLanguageTag("Hello world")), "lang 英文 → en");
        SingingPlan zhTw = SingingPlan.fromLyrics("這個我們說愛\n這個我們說愛", "", "");
        check("zh-TW".equals(zhTw.languageTag()), "plan languageTag 跟歌詞");
        check(Locale.TRADITIONAL_CHINESE.equals(SingingCenter.localeForTag("zh-TW")),
                "localeForTag zh-TW");
        check(Locale.SIMPLIFIED_CHINESE.equals(SingingCenter.localeForTag("zh")),
                "localeForTag zh");
        check(Locale.JAPANESE.equals(SingingCenter.localeForTag("ja")), "localeForTag ja");
        check(Locale.KOREAN.equals(SingingCenter.localeForTag("ko")), "localeForTag ko");
        check("ru".equals(SingingCenter.localeForTag("ru").getLanguage()), "localeForTag ru");
        check(Locale.ENGLISH.equals(SingingCenter.localeForTag("en")), "localeForTag en");
    }

    private static void testSingingCenterPrepareAndPerform() throws Exception {
        TtsCenter tts = new TtsCenter();
        SingingCenter sc = new SingingCenter(null, tts);
        JSONObject noArgs = new JSONObject();

        tts.ready = false;
        SingingCenter.PrepareResult pr = sc.prepare(noArgs);
        check(pr.prepared == null && pr.error != null && pr.error.contains("not ready"),
                "prepare TTS 未 ready → 錯誤");
        tts.ready = true;
        tts.singing = true;
        pr = sc.prepare(noArgs);
        check(pr.error != null && pr.error.contains("already singing"), "prepare 正在唱 → 錯誤");
        tts.singing = false;

        // 冇 YouTubeMusic、冇歌名 → 預設《小星星》（唔會停任何歌）
        pr = sc.prepare(noArgs);
        check(pr.error == null && pr.prepared != null
                        && SingingCenter.DEFAULT_TITLE.equals(pr.prepared.title)
                        && pr.prepared.plan.size() == 6,
                "prepare 無歌 → 預設小星星 (err=" + pr.error + ")");
        SingingCenter.Prepared defaultPrepared = pr.prepared;

        // 明確歌名但 YouTubeMusic 未 ready → 錯誤，唔會偷偷播預設
        pr = sc.prepare(new JSONObject().put("query", "晴天"));
        check(pr.prepared == null && pr.error != null && pr.error.contains("YouTube Music"),
                "prepare 明確歌名但 YT 未 ready → 錯誤");

        // perform 各結果映射
        tts.singCalls = 0;
        tts.nextOutcome = TtsCenter.SING_COMPLETED;
        SonarCenter.McpResult r = sc.perform(defaultPrepared);
        check(!r.isError && r.resultText.contains("finished singing the whole song")
                        && r.resultText.contains("6 lyric lines") && tts.singCalls == 1
                        && tts.lastLines != null && tts.lastLines.size() == 6
                        && Locale.SIMPLIFIED_CHINESE.equals(tts.lastLocale),
                "perform COMPLETED 回報唱完整首＋傳啱 lines/locale");
        tts.nextOutcome = TtsCenter.SING_STOPPED;
        r = sc.perform(defaultPrepared);
        check(!r.isError && r.resultText.contains("stopped"), "perform STOPPED");
        tts.nextOutcome = TtsCenter.SING_ERROR;
        r = sc.perform(defaultPrepared);
        check(r.isError && r.resultText.contains("failed"), "perform ERROR");
        tts.nextOutcome = TtsCenter.SING_BUSY;
        r = sc.perform(defaultPrepared);
        check(r.isError && r.resultText.contains("already singing"), "perform BUSY");
        tts.nextOutcome = TtsCenter.SING_NOT_READY;
        r = sc.perform(defaultPrepared);
        check(r.isError && r.resultText.contains("not ready"), "perform NOT_READY");

        // 用真 YouTubeMusicController＋預載快取：title/artist 歌詞 → plan
        AudioCenter audio = new AudioCenter();
        YouTubeMusicController yt = newYt(audio);
        try {
            @SuppressWarnings("unchecked")
            Map<String, String> cache = (Map<String, String>) field(yt, "lyricsCache");
            @SuppressWarnings("unchecked")
            Map<String, Long> miss = (Map<String, Long>) field(yt, "lyricsMiss");

            cache.put("Sing Me|Singer", new JSONObject()
                    .put("ok", true).put("title", "Sing Me").put("artist", "Singer")
                    .put("album", "").put("duration", 90).put("instrumental", false)
                    .put("plainLyrics", "第一句\n第二句\n第三句")
                    .put("syncedLyrics", "[00:01.00]第一句\n[00:03.00]第二句\n[00:05.00]第三句")
                    .put("source", "lrclib.net").toString());
            SingingCenter scYt = new SingingCenter(yt, tts);
            pr = scYt.prepare(new JSONObject().put("title", "Sing Me").put("artist", "Singer"));
            check(pr.error == null && pr.prepared != null
                            && "Sing Me".equals(pr.prepared.title)
                            && "Singer".equals(pr.prepared.artist)
                            && pr.prepared.plan.size() == 3,
                    "prepare title/artist 快取歌詞 (err=" + pr.error + ")");

            // 無參數、目前播放中嘅歌（status 有 track）→ 用該歌歌詞，唔用預設歌
            audio.statusJson = "{\"ok\":true,\"hasTrack\":true,\"playing\":true,\"positionMs\":1000,"
                    + "\"durationMs\":90000,\"name\":\"Sing Me\",\"source\":\"youtube\","
                    + "\"videoId\":\"\",\"stopSeq\":1}";
            cache.put("Sing Me|", new JSONObject()
                    .put("ok", true).put("title", "Sing Me").put("artist", "")
                    .put("album", "").put("duration", 90).put("instrumental", false)
                    .put("plainLyrics", "播放中嘅歌詞一\n播放中嘅歌詞二")
                    .put("syncedLyrics", "").put("source", "lrclib.net").toString());
            pr = scYt.prepare(noArgs);
            check(pr.error == null && pr.prepared != null
                            && pr.prepared.plan.size() == 2
                            && pr.prepared.plan.lines().get(0).text.contains("播放中"),
                    "prepare 無參數用目前播放歌歌詞 (err=" + pr.error + ")");

            // 目前播放中係純音樂 → 非 explicit 退回預設歌
            audio.statusJson = "{\"ok\":true,\"hasTrack\":true,\"playing\":true,\"positionMs\":1000,"
                    + "\"durationMs\":60000,\"name\":\"Interlude\",\"source\":\"youtube\","
                    + "\"videoId\":\"instrOnly01\",\"stopSeq\":1}";
            cache.put("instrOnly01", new JSONObject()
                    .put("ok", true).put("title", "Interlude").put("artist", "Someone")
                    .put("album", "").put("duration", 60).put("instrumental", true)
                    .put("plainLyrics", "").put("syncedLyrics", "").put("source", "lrclib.net").toString());
            pr = scYt.prepare(noArgs);
            check(pr.error == null && pr.prepared != null
                            && SingingCenter.DEFAULT_TITLE.equals(pr.prepared.title),
                    "prepare 目前播放純音樂 → 預設歌 (err=" + pr.error + ")");

            // 明確指定純音樂 → 錯誤
            audio.statusJson = "{\"ok\":true,\"hasTrack\":false,\"playing\":false,\"positionMs\":0,"
                    + "\"durationMs\":0,\"name\":null,\"source\":null,\"videoId\":null}";
            pr = scYt.prepare(new JSONObject().put("videoId", "instrOnly01").put("title", "Interlude"));
            check(pr.prepared == null && pr.error != null && pr.error.contains("instrumental"),
                    "prepare 明確指定純音樂 → instrumental 錯誤");

            // 明確指定但找不到歌詞（negative cache，唔上網）→ 錯誤
            miss.put("q|no such song|0", Long.valueOf(System.currentTimeMillis()));
            pr = scYt.prepare(new JSONObject().put("query", "No Such Song"));
            check(pr.prepared == null && pr.error != null && pr.error.contains("lyrics not found"),
                    "prepare 明確指定搵唔到歌詞 → 錯誤 (got " + pr.error + ")");

            // 明確指定搵到歌詞但全部係 metadata → 錯誤
            cache.put("Meta Song|", new JSONObject()
                    .put("ok", true).put("title", "Meta Song").put("artist", "")
                    .put("album", "").put("duration", 10).put("instrumental", false)
                    .put("plainLyrics", "[Verse]\n...\n作詞：某人")
                    .put("syncedLyrics", "").put("source", "lrclib.net").toString());
            pr = scYt.prepare(new JSONObject().put("title", "Meta Song"));
            check(pr.prepared == null && pr.error != null && pr.error.contains("no singable lyrics"),
                    "prepare 明確指定得 metadata → 錯誤 (got " + pr.error + ")");
        } finally {
            yt.shutdown();
        }
    }

    public static void main(String[] args) {
        try {
            testPlanCleansPlainLyrics();
            testPlanSyncedAndLimits();
            testLanguageDetection();
            testSingingCenterPrepareAndPerform();
        } catch (Throwable t) {
            failed++;
            System.out.println("FAIL uncaught: " + t);
            t.printStackTrace(System.out);
        }
        System.out.println("SingingTest: " + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
