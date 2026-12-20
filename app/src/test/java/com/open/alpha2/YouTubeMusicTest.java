package com.open.alpha2;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * YouTubeMusicController／YouTubeAudioProxy 單元測試（零 JUnit 依賴，main() 風格，與其他 *Test 一致）。
 * 由 scripts/test-youtube-music.py 編譯並執行（android／app 依賴用 app/src/test/stubs 內的最小 stub）。
 *
 * 覆蓋：album header 歌手、playlist continuation、最愛（冪等／上限／備份／save 失敗）、下載取消、
 * 本機 library、play 序號（被取代／stop）、resolve deadline、版本覆寫、proxy 過期 URL 自動重新 resolve。
 */
public final class YouTubeMusicTest {
    private static int passed = 0;
    private static int failed = 0;

    private static void check(boolean ok, String name) {
        if (ok) passed++; else { failed++; System.out.println("FAIL " + name); }
    }

    // ------------------------------------------------------------------ 偽造物件／反射輔助

    static final class FakePrefs implements SharedPreferences {
        final Map<String, String> map = new HashMap<String, String>();
        volatile boolean failCommit;

        @Override public Map<String, ?> getAll() { return new HashMap<String, Object>(map); }
        @Override public String getString(String k, String d) { return map.containsKey(k) ? map.get(k) : d; }
        @Override public Set<String> getStringSet(String k, Set<String> d) { return d; }
        @Override public int getInt(String k, int d) { return d; }
        @Override public long getLong(String k, long d) { return d; }
        @Override public float getFloat(String k, float d) { return d; }
        @Override public boolean getBoolean(String k, boolean d) { return d; }
        @Override public boolean contains(String k) { return map.containsKey(k); }
        @Override public Editor edit() { return new Ed(); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}

        final class Ed implements Editor {
            final Map<String, String> pending = new HashMap<String, String>();
            @Override public Editor putString(String k, String v) { pending.put(k, v); return this; }
            @Override public Editor putStringSet(String k, Set<String> v) { return this; }
            @Override public Editor putInt(String k, int v) { return this; }
            @Override public Editor putLong(String k, long v) { return this; }
            @Override public Editor putFloat(String k, float v) { return this; }
            @Override public Editor putBoolean(String k, boolean v) { return this; }
            @Override public Editor remove(String k) { pending.put(k, null); return this; }
            @Override public Editor clear() { return this; }
            @Override public boolean commit() {
                if (failCommit) return false;
                for (Map.Entry<String, String> e : pending.entrySet()) {
                    if (e.getValue() == null) map.remove(e.getKey()); else map.put(e.getKey(), e.getValue());
                }
                return true;
            }
            @Override public void apply() { commit(); }
        }
    }

    private static Object field(Object o, String name) throws Exception {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }

    private static Object invoke(Object target, Class<?> cls, String name, Class<?>[] types, Object... args)
            throws Exception {
        Method m = cls.getDeclaredMethod(name, types);
        m.setAccessible(true);
        try {
            return m.invoke(target, args);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception) throw (Exception) e.getCause();
            throw e;
        }
    }

    private static YouTubeMusicController newController(FakePrefs prefs, AudioCenter audio) {
        Context ctx = new Context();
        ctx.prefs = prefs;
        YouTubeMusicController yt = new YouTubeMusicController(ctx, audio);
        yt.setRegionDetectorForTest(null); // 單元測試不要真是上網偵測 IP 地區
        return yt;
    }

    private static Map<String, String> q(String... kv) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private static JSONObject json(HttpServer.ApiResponse r) throws Exception {
        return new JSONObject(r.body);
    }

    private static JSONObject runs(String... texts) throws Exception {
        JSONArray arr = new JSONArray();
        for (String t : texts) arr.put(new JSONObject().put("text", t));
        return new JSONObject().put("runs", arr);
    }

    /** 一行 musicResponsiveListItemRenderer：title／（可選）artist 欄／時長。 */
    private static JSONObject trackItem(String videoId, String title, String artistCol, String duration)
            throws Exception {
        JSONArray flex = new JSONArray();
        flex.put(new JSONObject().put("musicResponsiveListItemFlexColumnRenderer",
                new JSONObject().put("text", runs(title))));
        if (artistCol != null) {
            flex.put(new JSONObject().put("musicResponsiveListItemFlexColumnRenderer",
                    new JSONObject().put("text", runs(artistCol))));
        }
        JSONObject li = new JSONObject()
                .put("flexColumns", flex)
                .put("playlistItemData", new JSONObject().put("videoId", videoId))
                .put("fixedColumns", new JSONArray().put(new JSONObject()
                        .put("musicResponsiveListItemFixedColumnRenderer",
                                new JSONObject().put("text", runs(duration)))));
        return new JSONObject().put("musicResponsiveListItemRenderer", li);
    }

    private static JSONObject continuationItem(String token) throws Exception {
        return new JSONObject().put("continuationItemRenderer", new JSONObject()
                .put("continuationEndpoint", new JSONObject()
                        .put("continuationCommand", new JSONObject().put("token", token))));
    }

    private static String vid(int n) {
        String base = "abcdefghij" + (char) ('a' + (n % 26)); // 11 個字元
        return base.substring(0, 10) + (char) ('A' + (n % 26));
    }

    // ------------------------------------------------------------------ 測試

    private static void testHelpers() {
        check("abc".equals(YouTubeMusicController.clip("  abc  ", 10)), "clip trims");
        check("ab".equals(YouTubeMusicController.clip("abcdef", 2)), "clip truncates");
        check("".equals(YouTubeMusicController.clip(null, 5)), "clip null");
        String emoji = "ab\uD83C\uDFB5cd"; // a b 🎵 c d
        String cut = YouTubeMusicController.clip(emoji, 3);
        check("ab".equals(cut), "clip 唔斬開 surrogate pair (got " + cut.length() + " chars)");

        check("https://i.ytimg.com/a.jpg".equals(YouTubeMusicController.sanitizeThumbnail(" https://i.ytimg.com/a.jpg ")), "thumbnail https ok");
        check("".equals(YouTubeMusicController.sanitizeThumbnail("http://x/a.jpg")), "thumbnail http rejected");
        check("".equals(YouTubeMusicController.sanitizeThumbnail("javascript:alert(1)")), "thumbnail javascript: rejected");
        StringBuilder longUrl = new StringBuilder("https://x/");
        for (int i = 0; i < 600; i++) longUrl.append('a');
        check("".equals(YouTubeMusicController.sanitizeThumbnail(longUrl.toString())), "thumbnail too long rejected");

        String red = YouTubeMusicController.redactUrl(
                "https://rr1---sn-abc.googlevideo.com/videoplayback?expire=123&sig=SECRET&ip=1.2.3.4");
        check("https://rr1---sn-abc.googlevideo.com/videoplayback".equals(red), "redactUrl 去走 query");
        check(!red.contains("SECRET") && !red.contains("1.2.3.4"), "redactUrl 唔含 token／IP");
        check("(url)".equals(YouTubeMusicController.redactUrl("not a url")), "redactUrl bad input");
    }

    private static void testAlbumHeader() throws Exception {
        // 新版 header：straplineTextOne ＝歌手
        JSONObject responsive = new JSONObject().put("musicResponsiveHeaderRenderer", new JSONObject()
                .put("title", runs("Fearless"))
                .put("straplineTextOne", runs("Taylor Swift"))
                .put("subtitle", runs("Album", " • ", "2008", " • ", "13 songs")));
        String[] a = YouTubeMusicController.albumHeaderInfo(new JSONObject().put("header", responsive));
        check("Taylor Swift".equals(a[0]), "新版 header 歌手 (got '" + a[0] + "')");
        check("Taylor Swift • 2008 • 13 songs".equals(a[1]), "新版 header 副標題 (got '" + a[1] + "')");
        check("Fearless".equals(a[2]), "新版 header 標題");

        // 舊版 header：歌手 run 帶 UC browseId
        JSONArray subRuns = new JSONArray()
                .put(new JSONObject().put("text", "Album"))
                .put(new JSONObject().put("text", " • "))
                .put(new JSONObject().put("text", "Daft Punk").put("navigationEndpoint",
                        new JSONObject().put("browseEndpoint", new JSONObject().put("browseId", "UCabc123"))))
                .put(new JSONObject().put("text", " • "))
                .put(new JSONObject().put("text", "2013"));
        JSONObject detail = new JSONObject().put("musicDetailHeaderRenderer", new JSONObject()
                .put("title", runs("Random Access Memories"))
                .put("subtitle", new JSONObject().put("runs", subRuns)));
        String[] b = YouTubeMusicController.albumHeaderInfo(new JSONObject().put("header", detail));
        check("Daft Punk".equals(b[0]), "舊版 header 歌手 (got '" + b[0] + "')");
        check("Daft Punk • 2013".equals(b[1]), "舊版 header 副標題 (got '" + b[1] + "')");

        // 找不到 header：歌手一定是空字串（空好過錯）
        String[] c = YouTubeMusicController.albumHeaderInfo(new JSONObject().put("header", new JSONObject()));
        check("".equals(c[0]) && "".equals(c[1]), "冇 header → 歌手空");
    }

    private static void testAlbumArtistNotDescription() throws Exception {
        YouTubeMusicController yt = newController(new FakePrefs(), new AudioCenter());
        String longDescription = "Fearless is the second studio album by American singer-songwriter Taylor Swift, "
                + "released in 2008 by Big Machine Records. Lorem ipsum dolor sit amet, consectetur adipiscing elit.";
        JSONObject shelf = new JSONObject().put("musicShelfRenderer", new JSONObject().put("contents",
                new JSONArray()
                        .put(trackItem(vid(1), "Fearless", null, "4:01"))
                        .put(trackItem(vid(2), "Fifteen", null, "4:54"))
                        .put(trackItem(vid(3), "Love Story", "Taylor Swift & Friend", "3:55"))));
        JSONObject root = new JSONObject()
                .put("microformat", new JSONObject().put("microformatDataRenderer", new JSONObject()
                        .put("title", "Fearless").put("description", longDescription)))
                .put("header", new JSONObject().put("musicResponsiveHeaderRenderer", new JSONObject()
                        .put("title", runs("Fearless"))
                        .put("straplineTextOne", runs("Taylor Swift"))
                        .put("subtitle", runs("Album", " • ", "2008"))))
                .put("contents", new JSONObject().put("sectionListRenderer", new JSONObject()
                        .put("contents", new JSONArray().put(shelf))));
        Object result = invoke(yt, YouTubeMusicController.class, "parseBrowseResponse",
                new Class<?>[] { String.class, String.class }, root.toString(), "MPREb_test1234");
        java.util.List<?> songs = (java.util.List<?>) field(result, "songs");
        check(songs.size() == 3, "album 解析 3 首 (got " + songs.size() + ")");
        String a0 = (String) field(songs.get(0), "artist");
        String a2 = (String) field(songs.get(2), "artist");
        check("Taylor Swift".equals(a0), "無歌手欄嘅歌 → 用 header 歌手，唔係 description (got '" + a0 + "')");
        check("Taylor Swift & Friend".equals(a2), "有歌手欄就用歌手欄 (got '" + a2 + "')");
        check("Fearless".equals(field(songs.get(0), "album")), "album 名");
        String subtitle = (String) field(result, "subtitle");
        check(subtitle != null && subtitle.length() < 60 && !subtitle.contains("Lorem"),
                "副標題係 header 嘅乾淨版，唔係成段 description (got '" + subtitle + "')");

        // 沒有 header 的退路：artist 空，副標題截短
        root.remove("header");
        Object result2 = invoke(yt, YouTubeMusicController.class, "parseBrowseResponse",
                new Class<?>[] { String.class, String.class }, root.toString(), "MPREb_test1234");
        java.util.List<?> songs2 = (java.util.List<?>) field(result2, "songs");
        check("".equals(field(songs2.get(0), "artist")), "冇 header → artist 空（唔係 description）");
        check(((String) field(result2, "subtitle")).length() <= 80, "冇 header → 副標題截到 80 字內");
    }

    private static void testPlaylistContinuation() throws Exception {
        YouTubeMusicController yt = newController(new FakePrefs(), new AudioCenter());
        JSONObject shelf = new JSONObject().put("musicPlaylistShelfRenderer", new JSONObject().put("contents",
                new JSONArray()
                        .put(trackItem(vid(1), "One", "Artist", "1:00"))
                        .put(trackItem(vid(2), "Two", "Artist", "2:00"))
                        .put(continuationItem("TOKEN_PAGE_2"))));
        JSONObject root = new JSONObject()
                .put("microformat", new JSONObject().put("microformatDataRenderer",
                        new JSONObject().put("title", "My Playlist")))
                .put("contents", new JSONObject().put("sectionListRenderer", new JSONObject()
                        .put("contents", new JSONArray().put(shelf))));
        Object result = invoke(yt, YouTubeMusicController.class, "parseBrowseResponse",
                new Class<?>[] { String.class, String.class }, root.toString(), "VLPLtest");
        check("TOKEN_PAGE_2".equals(field(result, "continuation")), "首頁帶出 continuation token");
        check(((java.util.List<?>) field(result, "songs")).size() == 2, "首頁 2 首（continuation item 唔當歌）");

        // 第二頁（新版 appendContinuationItemsAction），含一首與首頁重覆的歌＋下一頁 token
        JSONObject page2 = new JSONObject().put("onResponseReceivedActions", new JSONArray().put(
                new JSONObject().put("appendContinuationItemsAction", new JSONObject().put("continuationItems",
                        new JSONArray()
                                .put(trackItem(vid(2), "Two", "Artist", "2:00"))
                                .put(trackItem(vid(3), "Three", "Artist", "3:00"))
                                .put(continuationItem("TOKEN_PAGE_3"))))));
        String next = YouTubeMusicController.parseBrowseContinuation(page2.toString(),
                (YouTubeMusicController.BrowseResult) result);
        check("TOKEN_PAGE_3".equals(next), "第二頁帶出下一個 token");
        check(((java.util.List<?>) field(result, "songs")).size() == 3, "第二頁新增 1 首，重覆嗰首去重 (got "
                + ((java.util.List<?>) field(result, "songs")).size() + ")");

        // 第三頁（舊版 continuationContents），沒有 token ＝ 完
        JSONObject page3 = new JSONObject().put("continuationContents", new JSONObject()
                .put("musicPlaylistShelfContinuation", new JSONObject().put("contents",
                        new JSONArray().put(trackItem(vid(4), "Four", "Artist", "4:00")))));
        String end = YouTubeMusicController.parseBrowseContinuation(page3.toString(),
                (YouTubeMusicController.BrowseResult) result);
        check("".equals(end), "最後一頁冇 token → 空字串");
        check(((java.util.List<?>) field(result, "songs")).size() == 4, "最終 4 首");

        // 舊版 token 位置：shelf.continuations[0].nextContinuationData
        JSONObject legacy = new JSONObject().put("continuationContents", new JSONObject()
                .put("musicPlaylistShelfContinuation", new JSONObject()
                        .put("contents", new JSONArray().put(trackItem(vid(5), "Five", "Artist", "5:00")))
                        .put("continuations", new JSONArray().put(new JSONObject().put("nextContinuationData",
                                new JSONObject().put("continuation", "LEGACY_TOKEN"))))));
        check("LEGACY_TOKEN".equals(YouTubeMusicController.parseBrowseContinuation(legacy.toString(),
                (YouTubeMusicController.BrowseResult) result)), "舊版 nextContinuationData token");
        check("".equals(YouTubeMusicController.parseBrowseContinuation("{}",
                (YouTubeMusicController.BrowseResult) result)), "未知結構 → 停（唔 loop）");
    }

    private static void testFavorites() throws Exception {
        FakePrefs prefs = new FakePrefs();
        YouTubeMusicController yt = newController(prefs, new AudioCenter());
        String id = "dQw4w9WgXcQ";

        JSONObject r1 = json(yt.favoritesToggleResponse(q("type", "song", "id", id, "title", "Never Gonna",
                "artist", "Rick", "thumbnail", "https://i.ytimg.com/a.jpg", "durationSeconds", "212")));
        check(r1.optBoolean("ok") && r1.optBoolean("favorite"), "toggle 加入");

        // favorite=true 重複：冪等，不會反轉
        JSONObject r2 = json(yt.favoritesToggleResponse(q("type", "song", "id", id, "favorite", "true")));
        check(r2.optBoolean("ok") && r2.optBoolean("favorite") && r2.getJSONArray("favorites").length() == 1,
                "favorite=true 對已收藏係冪等");
        // 無 favorite 參數：舊 toggle 行為
        JSONObject r3 = json(yt.favoritesToggleResponse(q("type", "song", "id", id)));
        check(r3.optBoolean("ok") && !r3.optBoolean("favorite") && r3.getJSONArray("favorites").length() == 0,
                "無 favorite 參數 → 維持 toggle（刪除）");
        // favorite=false 對未收藏：冪等
        JSONObject r4 = json(yt.favoritesToggleResponse(q("type", "song", "id", id, "favorite", "false")));
        check(r4.optBoolean("ok") && !r4.optBoolean("favorite") && r4.getJSONArray("favorites").length() == 0,
                "favorite=false 對未收藏係冪等");
        // favorite=false 重試兩次都一致
        yt.favoritesToggleResponse(q("type", "song", "id", id, "favorite", "true"));
        yt.favoritesToggleResponse(q("type", "song", "id", id, "favorite", "false"));
        JSONObject r5 = json(yt.favoritesToggleResponse(q("type", "song", "id", id, "favorite", "false")));
        check(!r5.optBoolean("favorite") && r5.getJSONArray("favorites").length() == 0, "重試 false 唔會變返 true");
        check(!json(yt.favoritesToggleResponse(q("type", "song", "id", id, "favorite", "maybe"))).optBoolean("ok"),
                "favorite 非法值 → 錯誤");

        // 長度上限／縮圖淨化
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 5000; i++) big.append('x');
        JSONObject r6 = json(yt.favoritesToggleResponse(q("type", "song", "id", id, "title", big.toString(),
                "artist", big.toString(), "album", big.toString(), "subtitle", big.toString(),
                "duration", big.toString(), "thumbnail", "http://insecure/a.jpg", "durationSeconds", "99999999")));
        JSONObject f = r6.getJSONArray("favorites").getJSONObject(0);
        check(f.getString("title").length() <= 200, "title ≤ 200");
        check(f.getString("artist").length() <= 120 && f.getString("album").length() <= 120, "artist／album ≤ 120");
        check(f.optString("subtitle", "").length() <= 200, "subtitle ≤ 200");
        check(f.optString("duration", "").length() <= 12, "duration ≤ 12");
        check(!f.has("thumbnail"), "非 https 縮圖唔入 prefs");
        check(f.optInt("durationSeconds", 0) <= 86400, "durationSeconds 上限");
        check(prefs.map.get("youtube_music_favorites_json").length() < 3000, "prefs 冇脹大");

        // 上限 200
        for (int i = 0; i < 230; i++) {
            yt.favoritesToggleResponse(q("type", "song", "id", vid(i) + "", "favorite", "true"));
        }
        // vid() 只得 26 種，所以用 browseId 類型補到 >200 條
        for (int i = 0; i < 230; i++) {
            yt.favoritesToggleResponse(q("type", "album", "id", "MPREb_" + String.format("%06d", i), "favorite", "true"));
        }
        check(json(yt.favoritesResponse()).getJSONArray("favorites").length() == 200, "最愛上限 200");

        // save 失敗：不可以回 ok:true，亦不可以改到已存的資料
        String before = prefs.map.get("youtube_music_favorites_json");
        prefs.failCommit = true;
        JSONObject fail = json(yt.favoritesToggleResponse(q("type", "song", "id", "zzzzzzzzzzz", "favorite", "true")));
        check(!fail.optBoolean("ok") && fail.optString("error").contains("could not save"), "commit 失敗 → ok:false");
        prefs.failCommit = false;
        check(before.equals(prefs.map.get("youtube_music_favorites_json")), "commit 失敗唔改已存資料");

        // 壞 JSON：不再刪走，原文備份
        FakePrefs bad = new FakePrefs();
        bad.map.put("youtube_music_favorites_json", "[{broken json");
        YouTubeMusicController yt2 = newController(bad, new AudioCenter());
        JSONObject list = json(yt2.favoritesResponse());
        check(list.optBoolean("ok") && list.getJSONArray("favorites").length() == 0, "壞 JSON → 空清單");
        check("[{broken json".equals(bad.map.get("youtube_music_favorites_corrupt_backup")), "壞 JSON 原文已備份");
        check("[{broken json".equals(bad.map.get("youtube_music_favorites_json")), "讀取唔會刪走主 key");
    }

    private static Object newJob(String jobId, String videoId, String state) throws Exception {
        Class<?> cls = Class.forName("com.open.alpha2.YouTubeMusicController$DownloadJob");
        Constructor<?> c = cls.getDeclaredConstructor(String.class, String.class, String.class, String.class);
        c.setAccessible(true);
        Object job = c.newInstance(jobId, videoId, "t", "a");
        Field st = cls.getDeclaredField("state");
        st.setAccessible(true);
        st.set(job, state);
        return job;
    }

    @SuppressWarnings("unchecked")
    private static void testDownloadCancelAndLibrary() throws Exception {
        AudioCenter audio = new AudioCenter();
        YouTubeMusicController yt = newController(new FakePrefs(), audio);
        Map<String, Object> jobs = (Map<String, Object>) field(yt, "downloadJobs");
        jobs.put("j1", newJob("j1", "aaaaaaaaaaa", "queued"));
        jobs.put("j2", newJob("j2", "bbbbbbbbbbb", "downloading"));
        jobs.put("j3", newJob("j3", "ccccccccccc", "done"));

        check(!json(yt.downloadCancelResponse(q())).optBoolean("ok"), "cancel 無參數 → 錯誤");
        JSONObject one = json(yt.downloadCancelResponse(q("videoId", "aaaaaaaaaaa")));
        check(one.optBoolean("ok") && one.optInt("cancelled") == 1, "按 videoId 取消 queued");
        check("cancelled".equals(field(jobs.get("j1"), "state")), "queued → 即刻 cancelled");
        check(!(Boolean) field(jobs.get("j2"), "cancelRequested"), "其他工作唔受影響");

        JSONObject all = json(yt.downloadCancelResponse(q("all", "true")));
        check(all.optInt("cancelled") == 1, "all=true 只計進行中（已 cancelled／done 唔計）");
        check((Boolean) field(jobs.get("j2"), "cancelRequested"), "downloading 設 cancelRequested");
        check("done".equals(field(jobs.get("j3"), "state")), "done 工作唔受影響");
        check(json(yt.downloadCancelResponse(q("jobId", "nope"))).optInt("cancelled") == 0, "未知 jobId → 0");

        // library：靠檔名 [videoId]
        File dir = AudioCenter.LOCAL_MUSIC_DIR;
        dir.mkdirs();
        for (File f : dir.listFiles()) f.delete();
        new File(dir, "Rick Astley - Never Gonna [dQw4w9WgXcQ].m4a").createNewFile();
        new File(dir, "Other [abcdefghijk].mp3").createNewFile();
        new File(dir, "Partial [PARTIALAAAA].m4a.part").createNewFile();
        new File(dir, "Local song without id.mp3").createNewFile();
        new File(dir, "Short [abc].mp3").createNewFile();
        JSONArray lib = json(yt.downloadStatusResponse()).getJSONArray("library");
        Set<String> ids = new java.util.HashSet<String>();
        for (int i = 0; i < lib.length(); i++) ids.add(lib.getString(i));
        check(ids.size() == 2 && ids.contains("dQw4w9WgXcQ") && ids.contains("abcdefghijk"),
                "library 列出已下載 videoId (got " + ids + ")");
        check(!ids.contains("PARTIALAAAA"), ".part 唔計");
        check(json(yt.downloadStatusResponse()).has("jobs"), "status 仍然有 jobs");
    }

    private static YouTubeMusicController.ResolvedStream fakeStream(String videoId) {
        return new YouTubeMusicController.ResolvedStream("http://127.0.0.1:1/" + videoId, videoId, "UA", ".m4a",
                "TEST", 100, 140, 128000, "audio/mp4");
    }

    /** 已下載的歌：直接播本機檔案，不 resolve、不上網；沒有下載的照舊串流；本機播放失敗會退回串流。 */
    private static void testPlayDownloadedOffline() throws Exception {
        final AudioCenter audio = new AudioCenter();
        final YouTubeMusicController yt = newController(new FakePrefs(), audio);
        final AtomicInteger resolveCalls = new AtomicInteger();
        yt.setStreamResolverForTest(new YouTubeMusicController.StreamResolver() {
            @Override
            public YouTubeMusicController.ResolvedStream resolve(String videoId, boolean preferAac,
                    YouTubeMusicController.Cancel cancel) {
                resolveCalls.incrementAndGet();
                return fakeStream(videoId);
            }
        });
        File dir = AudioCenter.LOCAL_MUSIC_DIR;
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File song = new File(dir, "Artist - Title [OfflineSong].m4a");
        java.io.FileOutputStream fos = new java.io.FileOutputStream(song);
        try { fos.write(new byte[] {1, 2, 3, 4}); } finally { fos.close(); }
        try {
            JSONObject r = json(yt.playResponse(q("videoId", "OfflineSong", "title", "My Title",
                    "durationSeconds", "212")));
            check(r.optBoolean("ok") && r.optBoolean("offline") && "youtube".equals(r.optString("source")),
                    "已下載：ok／offline／source 仍然係 youtube");
            check(resolveCalls.get() == 0, "已下載：完全冇 resolve（唔上網）");
            check(song.getAbsolutePath().equals(audio.lastPlayUrl), "已下載：播放路徑係本機檔案 (got " + audio.lastPlayUrl + ")");
            check("OfflineSong".equals(audio.lastPlayVideoId) && audio.lastPlayDurationSeconds == 212,
                    "已下載：videoId／歌長照傳畀 player");

            // 歌長格式錯：當沒有，不影響播放
            JSONObject bad = json(yt.playResponse(q("videoId", "OfflineSong", "durationSeconds", "abc")));
            check(bad.optBoolean("ok") && audio.lastPlayDurationSeconds == 0, "歌長格式錯：當 0，照播");

            // 未下載的歌：照舊 resolve＋proxy
            JSONObject other = json(yt.playResponse(q("videoId", "aaaaaaaaaaa", "title", "Other")));
            check(other.optBoolean("ok") && !other.has("offline") && resolveCalls.get() == 1
                    && audio.lastPlayUrl.startsWith("http://127.0.0.1:"), "未下載：照舊 resolve 後經 proxy 串流");

            // 本機播放起不到：退回串流
            audio.playResultSequence = new boolean[] {false, true};
            int before = resolveCalls.get();
            JSONObject fb = json(yt.playResponse(q("videoId", "OfflineSong", "title", "Fallback")));
            check(fb.optBoolean("ok") && !fb.has("offline") && resolveCalls.get() == before + 1
                    && audio.lastPlayUrl.startsWith("http://127.0.0.1:"), "本機播放失敗：自動退回串流");
        } finally {
            //noinspection ResultOfMethodCallIgnored
            song.delete();
            yt.shutdown();
        }
    }

    /** hl 跟 Android 系統語言、gl 跟 IP（手動值先蓋過）；已下載清單 libraryItems。 */
    private static void testLocaleRegionAndLibraryItems() throws Exception {
        // hl：Locale 對應 YouTube 的 hl
        check("zh-HK".equals(YouTubeMusicController.hlFromLocale(new java.util.Locale("zh", "HK"))), "hl: zh_HK → zh-HK");
        check("zh-HK".equals(YouTubeMusicController.hlFromLocale(new java.util.Locale("zh", "MO"))), "hl: zh_MO → zh-HK");
        check("zh-TW".equals(YouTubeMusicController.hlFromLocale(new java.util.Locale("zh", "TW"))), "hl: zh_TW → zh-TW");
        check("zh-CN".equals(YouTubeMusicController.hlFromLocale(new java.util.Locale("zh", "CN"))), "hl: zh_CN → zh-CN");
        check("zh-TW".equals(YouTubeMusicController.hlFromLocale(java.util.Locale.forLanguageTag("zh-Hant"))), "hl: zh-Hant（冇地區）→ zh-TW");
        check("zh-CN".equals(YouTubeMusicController.hlFromLocale(java.util.Locale.forLanguageTag("zh-Hans"))), "hl: zh-Hans → zh-CN");
        check("en".equals(YouTubeMusicController.hlFromLocale(java.util.Locale.US)), "hl: en_US → en");
        check("ja".equals(YouTubeMusicController.hlFromLocale(java.util.Locale.JAPAN)), "hl: ja_JP → ja");
        check("he".equals(YouTubeMusicController.hlFromLocale(new java.util.Locale("iw"))), "hl: 舊碼 iw → he");
        check("id".equals(YouTubeMusicController.hlFromLocale(new java.util.Locale("in"))), "hl: 舊碼 in → id");

        // IP 地區回應解析
        String trace = "fl=1\nh=www.cloudflare.com\nip=1.2.3.4\nts=1\nloc=HK\ncolo=HKG\n";
        check("HK".equals(YouTubeMusicController.IpRegionDetector.parseCountry(trace)), "地區：cloudflare trace loc=HK");
        check("TW".equals(YouTubeMusicController.IpRegionDetector.parseCountry("{\"ip\":\"1.2.3.4\",\"country\":\"tw\"}")), "地區：country.is JSON（細楷轉大楷）");
        check(YouTubeMusicController.IpRegionDetector.parseCountry("loc=XX\n") == null, "地區：XX＝未知，唔當真");
        check(YouTubeMusicController.IpRegionDetector.parseCountry("loc=T1\n") == null, "地區：T1（Tor）唔當真");
        check(YouTubeMusicController.IpRegionDetector.parseCountry("<html>blocked</html>") == null, "地區：垃圾回應 → null");

        final YouTubeMusicController yt = newController(new FakePrefs(), new AudioCenter());
        try {
            JSONObject st = json(yt.settingsResponse());
            check("android".equals(st.optString("hlSource")) && "ip-pending".equals(st.optString("glSource")),
                    "預設：語言跟 Android、地區等 IP（未偵測＝ip-pending）");
            check("".equals(st.optString("gl")), "未偵測到地區：gl 為空（唔送，YouTube 自己按 IP 判斷）");

            yt.setRegionDetectorForTest(new YouTubeMusicController.RegionDetector() {
                @Override public String detect() { return "HK"; }
            });
            check(yt.refreshRegionNowForTest(), "偵測成功");
            st = json(yt.settingsResponse());
            check("HK".equals(st.optString("gl")) && "ip".equals(st.optString("glSource")), "地區跟 IP：gl=HK／source=ip");

            yt.setRegionDetectorForTest(new YouTubeMusicController.RegionDetector() {
                @Override public String detect() throws java.io.IOException { throw new java.io.IOException("offline"); }
            });
            check(!yt.refreshRegionNowForTest(), "偵測失敗唔擲 exception");

            // 手動值蓋過；auto 還原
            st = json(yt.settingsSetResponse(q("hl", "ja", "gl", "us")));
            check("ja".equals(st.optString("hl")) && "manual".equals(st.optString("hlSource"))
                    && "US".equals(st.optString("gl")) && "manual".equals(st.optString("glSource")), "手動 hl／gl 蓋過自動值");
            st = json(yt.settingsSetResponse(q("hl", "auto", "gl", "auto")));
            check("android".equals(st.optString("hlSource")) && !"manual".equals(st.optString("glSource")),
                    "hl／gl 設 auto：還原做跟 Android／跟 IP");

            // 已下載清單
            File dir = AudioCenter.LOCAL_MUSIC_DIR;
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File a = new File(dir, "Some Artist - Some Title [LibItem0001].m4a");
            File b = new File(dir, "Title Only [LibItem0002].mp3");
            try {
                java.io.FileOutputStream f1 = new java.io.FileOutputStream(a);
                try { f1.write(new byte[] {1, 2, 3}); } finally { f1.close(); }
                java.io.FileOutputStream f2 = new java.io.FileOutputStream(b);
                try { f2.write(new byte[] {1}); } finally { f2.close(); }
                //noinspection ResultOfMethodCallIgnored
                a.setLastModified(System.currentTimeMillis() - 60_000);
                Thread.sleep(2100); // 等 library 掃描 cache（2 秒）過期
                JSONObject plain = json(yt.downloadStatusResponse(q()));
                check(plain.has("library") && !plain.has("libraryItems"), "status 預設唔帶 libraryItems");
                JSONObject withItems = json(yt.downloadStatusResponse(q("items", "1")));
                org.json.JSONArray arr = withItems.optJSONArray("libraryItems");
                JSONObject first = null, second = null;
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.getJSONObject(i);
                        if ("LibItem0001".equals(o.optString("videoId"))) first = o;
                        if ("LibItem0002".equals(o.optString("videoId"))) second = o;
                    }
                }
                check(first != null && "Some Artist".equals(first.optString("artist"))
                        && "Some Title".equals(first.optString("title")), "libraryItems：拆出歌手／歌名");
                check(second != null && "".equals(second.optString("artist"))
                        && "Title Only".equals(second.optString("title")), "libraryItems：冇 ' - ' 就成個做歌名");
            } finally {
                //noinspection ResultOfMethodCallIgnored
                a.delete();
                //noinspection ResultOfMethodCallIgnored
                b.delete();
            }
        } finally {
            yt.shutdown();
        }
    }

    private static void testPlaySequencing() throws Exception {
        final AudioCenter audio = new AudioCenter();
        final YouTubeMusicController yt = newController(new FakePrefs(), audio);
        final CountDownLatch aEntered = new CountDownLatch(1);
        final CountDownLatch releaseA = new CountDownLatch(1);
        final AtomicReference<YouTubeMusicController.Cancel> cancelOfA =
                new AtomicReference<YouTubeMusicController.Cancel>();
        yt.setStreamResolverForTest(new YouTubeMusicController.StreamResolver() {
            @Override
            public YouTubeMusicController.ResolvedStream resolve(String videoId, boolean preferAac,
                    YouTubeMusicController.Cancel cancel) throws java.io.IOException {
                if ("aaaaaaaaaaa".equals(videoId)) {
                    cancelOfA.set(cancel);
                    aEntered.countDown();
                    try {
                        if (!releaseA.await(10, TimeUnit.SECONDS)) throw new java.io.IOException("test timeout");
                    } catch (InterruptedException e) {
                        throw new java.io.IOException("interrupted");
                    }
                }
                return fakeStream(videoId);
            }
        });

        // 場景 1：A 慢（resolve 中），B 快；B 先播，A 完成後必須放棄，不可以蓋走 B
        final AtomicReference<JSONObject> aResult = new AtomicReference<JSONObject>();
        Thread ta = new Thread(new Runnable() {
            @Override public void run() {
                try { aResult.set(json(yt.playResponse(q("videoId", "aaaaaaaaaaa", "title", "A")))); }
                catch (Exception e) { e.printStackTrace(); }
            }
        });
        ta.start();
        check(aEntered.await(5, TimeUnit.SECONDS), "A 進入 resolve");
        JSONObject b = json(yt.playResponse(q("videoId", "bbbbbbbbbbb", "title", "B")));
        check(b.optBoolean("ok") && audio.playCalls == 1 && "bbbbbbbbbbb".equals(audio.lastPlayVideoId), "B 正常播放");
        check(cancelOfA.get() != null && cancelOfA.get().cancelled(), "B 一發出，A 嘅 Cancel 即變 true（resolve 可中途放棄）");
        releaseA.countDown();
        ta.join(5000);
        JSONObject a = aResult.get();
        check(a != null && !a.optBoolean("ok") && a.optBoolean("superseded"), "A 完成後被標記 superseded");
        check(audio.playCalls == 1 && "bbbbbbbbbbb".equals(audio.lastPlayVideoId), "A 冇蓋走 B（playCalls 仍然係 1）");
        check(audio.lastPlayUrl != null && audio.lastPlayUrl.startsWith("http://127.0.0.1:"), "播放 URL 經本機 proxy");

        // 場景 2：A resolve 中時使用者按 stop → A 完成後不可以才開聲
        final CountDownLatch aEntered2 = new CountDownLatch(1);
        final CountDownLatch releaseA2 = new CountDownLatch(1);
        yt.setStreamResolverForTest(new YouTubeMusicController.StreamResolver() {
            @Override
            public YouTubeMusicController.ResolvedStream resolve(String videoId, boolean preferAac,
                    YouTubeMusicController.Cancel cancel) throws java.io.IOException {
                aEntered2.countDown();
                try { releaseA2.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { }
                return fakeStream(videoId);
            }
        });
        final AtomicReference<JSONObject> r2 = new AtomicReference<JSONObject>();
        final int callsBefore = audio.playCalls;
        Thread t2 = new Thread(new Runnable() {
            @Override public void run() {
                try { r2.set(json(yt.playResponse(q("videoId", "ccccccccccc")))); } catch (Exception e) { e.printStackTrace(); }
            }
        });
        t2.start();
        aEntered2.await(5, TimeUnit.SECONDS);
        yt.stopResponse();
        releaseA2.countDown();
        t2.join(5000);
        check(audio.stopCalls == 1, "stopResponse 照常停播放器");
        check(r2.get() != null && r2.get().optBoolean("superseded") && audio.playCalls == callsBefore,
                "stop 之後完成嘅 play 被放棄，唔會開聲");

        // 場景 3：resolve 拋錯但已經被取代 → 回 superseded（不是「播放失敗」錯誤）
        yt.setStreamResolverForTest(new YouTubeMusicController.StreamResolver() {
            @Override
            public YouTubeMusicController.ResolvedStream resolve(String videoId, boolean preferAac,
                    YouTubeMusicController.Cancel cancel) throws java.io.IOException {
                yt.cancelPendingPlay();
                throw new java.io.IOException("cancelled");
            }
        });
        JSONObject r3 = json(yt.playResponse(q("videoId", "ddddddddddd")));
        check(r3.optBoolean("superseded") && !r3.optString("error").contains("failed"), "取消導致嘅 resolve 失敗 → superseded");

        // 場景 4：真是失敗 → 正常錯誤
        yt.setStreamResolverForTest(new YouTubeMusicController.StreamResolver() {
            @Override
            public YouTubeMusicController.ResolvedStream resolve(String videoId, boolean preferAac,
                    YouTubeMusicController.Cancel cancel) throws java.io.IOException {
                throw new java.io.IOException("all clients failed");
            }
        });
        JSONObject r4 = json(yt.playResponse(q("videoId", "eeeeeeeeeee")));
        check(!r4.optBoolean("ok") && !r4.optBoolean("superseded") && r4.optString("error").contains("all clients failed"),
                "真失敗 → 錯誤訊息保留");
        check(!json(yt.playResponse(q("videoId", "short"))).optBoolean("ok"), "非法 videoId → 錯誤");
    }

    private static void testResolveBudget() throws Exception {
        StringBuilder errs = new StringBuilder("VISIONOS: x");
        try {
            YouTubeMusicController.checkResolveBudget(System.currentTimeMillis() - 1, null, errs);
            check(false, "過咗 deadline 應該 throw");
        } catch (java.io.IOException e) {
            check(e.getMessage().startsWith("resolve timed out") && e.getMessage().contains("VISIONOS"),
                    "deadline → resolve timed out（帶已有錯誤）");
        }
        try {
            YouTubeMusicController.checkResolveBudget(System.currentTimeMillis() + 60_000,
                    new YouTubeMusicController.Cancel() { @Override public boolean cancelled() { return true; } }, errs);
            check(false, "cancelled 應該 throw");
        } catch (java.io.IOException e) {
            check("cancelled".equals(e.getMessage()), "被取消 → throw cancelled");
        }
        YouTubeMusicController.checkResolveBudget(System.currentTimeMillis() + 60_000, null, errs); // 不 throw
        check(true, "未到 deadline 唔 throw");
    }

    @SuppressWarnings("unchecked")
    private static void testLyricsNegativeCache() throws Exception {
        YouTubeMusicController yt = newController(new FakePrefs(), new AudioCenter());
        Map<String, Long> miss = (Map<String, Long>) field(yt, "lyricsMiss");
        // 預先放一個新鮮的 miss：必須立即回「找不到」而不是走網絡（走網絡的話 title 空會回另一種錯誤）
        miss.put("dQw4w9WgXcQ", Long.valueOf(System.currentTimeMillis()));
        JSONObject r = json(yt.lyricsResponse(q("videoId", "dQw4w9WgXcQ")));
        check(!r.optBoolean("ok") && "lyrics not found".equals(r.optString("error")), "新鮮 miss → 即刻回 lyrics not found（唔走網絡）");
        check(!json(yt.lyricsResponse(q())).optBoolean("ok"), "無 title／videoId → 錯誤");
        // negative cache 有上限（LRU）：塞入大量 key 之後不會無限增長
        for (int i = 0; i < 500; i++) miss.put("k" + i, Long.valueOf(System.currentTimeMillis()));
        check(miss.size() <= 60, "lyricsMiss 有上限 (size=" + miss.size() + ")");
    }

    private static void testVersionOverride() throws Exception {
        FakePrefs prefs = new FakePrefs();
        prefs.map.put("youtube_music_web_remix_version", "1.20271231.01.00");
        YouTubeMusicController yt = newController(prefs, new AudioCenter());
        JSONObject ctx = (JSONObject) invoke(yt, YouTubeMusicController.class, "contextJson", new Class<?>[0]);
        check("1.20271231.01.00".equals(ctx.getJSONObject("client").getString("clientVersion")), "合法版本字串覆寫生效");

        FakePrefs bad = new FakePrefs();
        bad.map.put("youtube_music_web_remix_version", "1.2\"; DROP");
        YouTubeMusicController yt2 = newController(bad, new AudioCenter());
        JSONObject ctx2 = (JSONObject) invoke(yt2, YouTubeMusicController.class, "contextJson", new Class<?>[0]);
        check("1.20260707.12.00".equals(ctx2.getJSONObject("client").getString("clientVersion")), "非法版本字串被忽略，用預設");
    }

    // ------------------------------------------------------------------ 代理：上游網址已過期

    private static byte[] httpGet(String url, String rangeHeader) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(5000);
        if (rangeHeader != null) c.setRequestProperty("Range", rangeHeader);
        int code = c.getResponseCode();
        if (code >= 400) {
            return ("HTTP " + code).getBytes("UTF-8");
        }
        InputStream in = c.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }

    private static void testProxyRefresh() throws Exception {
        final AtomicInteger oldHits = new AtomicInteger();
        final AtomicInteger newHits = new AtomicInteger();
        final AtomicReference<String> lastRange = new AtomicReference<String>();
        com.sun.net.httpserver.HttpServer upstream =
                com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/old", new com.sun.net.httpserver.HttpHandler() {
            @Override public void handle(com.sun.net.httpserver.HttpExchange ex) throws java.io.IOException {
                oldHits.incrementAndGet();
                ex.sendResponseHeaders(403, -1);
                ex.close();
            }
        });
        upstream.createContext("/new", new com.sun.net.httpserver.HttpHandler() {
            @Override public void handle(com.sun.net.httpserver.HttpExchange ex) throws java.io.IOException {
                newHits.incrementAndGet();
                lastRange.set(ex.getRequestHeaders().getFirst("Range"));
                byte[] body = "FRESH-AUDIO".getBytes("UTF-8");
                ex.getResponseHeaders().add("Content-Type", "audio/mp4");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            }
        });
        upstream.createContext("/gone", new com.sun.net.httpserver.HttpHandler() {
            @Override public void handle(com.sun.net.httpserver.HttpExchange ex) throws java.io.IOException {
                ex.sendResponseHeaders(404, -1);
                ex.close();
            }
        });
        upstream.start();
        String base = "http://127.0.0.1:" + upstream.getAddress().getPort();
        YouTubeAudioProxy proxy = new YouTubeAudioProxy();
        try {
            final AtomicInteger refreshes = new AtomicInteger();
            final String freshUrl = base + "/new";
            String proxied = proxy.register(base + "/old", "UA", ".m4a", "dQw4w9WgXcQ",
                    new YouTubeAudioProxy.Refresher() {
                        @Override public YouTubeAudioProxy.Upstream refresh(String videoId) {
                            refreshes.incrementAndGet();
                            return new YouTubeAudioProxy.Upstream(freshUrl, "UA2", ".m4a");
                        }
                    });
            byte[] body = httpGet(proxied, "bytes=0-");
            check("FRESH-AUDIO".equals(new String(body, "UTF-8")), "上游 403 → 自動 refresh → 客戶端攞到新內容 (got " + new String(body, "UTF-8") + ")");
            check(refreshes.get() == 1 && oldHits.get() == 1 && newHits.get() == 1, "refresh 一次、舊 URL 打一次、新 URL 打一次");
            check("bytes=0-".equals(lastRange.get()), "Range header 重試時照樣轉發");
            // 後續 request 直接用新 URL，不再 refresh
            httpGet(proxied, "bytes=100-");
            check(refreshes.get() == 1 && oldHits.get() == 1 && newHits.get() == 2, "之後嘅 request 直接用新 URL");

            // refresher 給回一條仍然 403 的 URL：只重試一次，之後 5 秒內不再 refresh（避免風暴）
            final AtomicInteger refreshes2 = new AtomicInteger();
            final String stillBad = base + "/old";
            String proxied2 = proxy.register(base + "/old", "UA", ".m4a", "abcdefghijk",
                    new YouTubeAudioProxy.Refresher() {
                        @Override public YouTubeAudioProxy.Upstream refresh(String videoId) {
                            refreshes2.incrementAndGet();
                            return new YouTubeAudioProxy.Upstream(stillBad + "?x=" + refreshes2.get(), "UA", ".m4a");
                        }
                    });
            byte[] bad1 = httpGet(proxied2, null);
            check("HTTP 403".equals(new String(bad1, "UTF-8")) && refreshes2.get() == 1, "refresh 後仍然 403 → 照回 403，只 refresh 一次");
            httpGet(proxied2, null);
            check(refreshes2.get() == 1, "5 秒內唔會再 refresh（限流）");

            // 404 不是過期：不觸發 refresh
            final AtomicInteger refreshes3 = new AtomicInteger();
            String proxied3 = proxy.register(base + "/gone", "UA", ".m4a", "zzzzzzzzzzz",
                    new YouTubeAudioProxy.Refresher() {
                        @Override public YouTubeAudioProxy.Upstream refresh(String videoId) {
                            refreshes3.incrementAndGet();
                            return null;
                        }
                    });
            check("HTTP 404".equals(new String(httpGet(proxied3, null), "UTF-8")) && refreshes3.get() == 0, "404 原樣轉發，唔 refresh");

            // 沒有 refresher（舊 3 參數 register）：403 原樣轉發
            String proxied4 = proxy.register(base + "/old", "UA", ".m4a");
            check("HTTP 403".equals(new String(httpGet(proxied4, null), "UTF-8")), "冇 refresher → 403 原樣轉發");

            check(YouTubeAudioProxy.isExpiredStatus(401) && YouTubeAudioProxy.isExpiredStatus(403)
                    && YouTubeAudioProxy.isExpiredStatus(410) && !YouTubeAudioProxy.isExpiredStatus(404)
                    && !YouTubeAudioProxy.isExpiredStatus(500), "isExpiredStatus 只認 401／403／410");
        } finally {
            proxy.shutdown();
            upstream.stop(0);
        }
    }

    /** MCP tool 本體（XiaozhiBridge 轉調）：參數校驗、播放／取代／停止、最愛、狀態；全部走真 controller。 */
    private static void testMcpTools() throws Exception {
        final AudioCenter audio = new AudioCenter();
        final YouTubeMusicController yt = newController(new FakePrefs(), audio);
        final AtomicInteger resolveCalls = new AtomicInteger();
        final AtomicInteger cancelDuringResolve = new AtomicInteger();
        yt.setStreamResolverForTest(new YouTubeMusicController.StreamResolver() {
            @Override
            public YouTubeMusicController.ResolvedStream resolve(String videoId, boolean preferAac,
                    YouTubeMusicController.Cancel cancel) {
                resolveCalls.incrementAndGet();
                if (cancelDuringResolve.get() > 0) yt.cancelPendingPlay(); // 模擬 resolve 期間來了更新的 stop
                return fakeStream(videoId);
            }
        });

        // 缺參數／非法參數：isError，不上網、不播
        SonarCenter.McpResult r = yt.mcpSearch(new JSONObject());
        check(r.isError && r.resultText.contains("missing required argument: q"), "mcpSearch 缺 q");
        r = yt.mcpBrowse(new JSONObject());
        check(r.isError && r.resultText.contains("missing required argument: browseId"), "mcpBrowse 缺 browseId");
        r = yt.mcpPlay(new JSONObject());
        check(r.isError && r.resultText.contains("either videoId or query"), "mcpPlay 冇 videoId 亦冇 query");
        r = yt.mcpPlay(new JSONObject().put("videoId", "bad"));
        check(r.isError && r.resultText.contains("invalid videoId") && audio.playCalls == 0,
                "mcpPlay 非法 videoId → 錯誤、冇播");

        // 按 videoId 播（不搜尋）：經同一個 playResponse，label 用 title
        r = yt.mcpPlay(new JSONObject().put("videoId", "aaaaaaaaaaa").put("title", "Hello"));
        check(!r.isError && r.resultText.contains("now playing \"Hello\"")
                && r.resultText.contains("videoId=aaaaaaaaaaa"), "mcpPlay videoId 成功 (got " + r.resultText + ")");
        check("aaaaaaaaaaa".equals(audio.lastPlayVideoId) && audio.playCalls == 1 && resolveCalls.get() == 1,
                "mcpPlay 真係交咗畀 player");

        // resolve 期間被 stop／新 play 取代：HTTP 明言不是錯誤，MCP 都不報 isError，亦不開聲
        cancelDuringResolve.set(1);
        int callsBefore = audio.playCalls;
        r = yt.mcpPlay(new JSONObject().put("videoId", "bbbbbbbbbbb"));
        check(!r.isError && r.resultText.contains("superseded") && audio.playCalls == callsBefore,
                "mcpPlay 被取代 → 非錯誤、冇開聲 (got " + r.resultText + ")");
        cancelDuringResolve.set(0);

        // stop：經 stopResponse 去到 player
        int stopsBefore = audio.stopCalls;
        r = yt.mcpStop();
        check(!r.isError && audio.stopCalls == stopsBefore + 1, "mcpStop 停咗 player");

        // 最愛：favorite 缺席 → 冪等加入；boolean false → 移除；列表不帶 thumbnail 等長欄位
        String id = "dQw4w9WgXcQ";
        r = yt.mcpFavorites();
        check(!r.isError && r.resultText.contains("no YouTube Music favorites yet"), "mcpFavorites 空");
        r = yt.mcpSetFavorite(new JSONObject().put("type", "song").put("id", id).put("title", "Never Gonna")
                .put("artist", "Rick"));
        check(!r.isError && r.resultText.contains("\"Never Gonna\" is in the YouTube Music favorites"),
                "mcpSetFavorite 預設加入 (got " + r.resultText + ")");
        r = yt.mcpSetFavorite(new JSONObject().put("type", "song").put("id", id));
        check(!r.isError && r.resultText.contains("is in the YouTube Music favorites"),
                "mcpSetFavorite 重複加入係冪等（唔會變 toggle 刪除）");
        r = yt.mcpFavorites();
        JSONObject favs = new JSONObject(r.resultText);
        JSONObject f0 = favs.getJSONArray("favorites").getJSONObject(0);
        check(!r.isError && favs.getJSONArray("favorites").length() == 1 && id.equals(f0.optString("id"))
                && "song".equals(f0.optString("type")) && "Rick".equals(f0.optString("artist"))
                && !f0.has("thumbnail") && !f0.has("addedAt"), "mcpFavorites 精簡欄位");
        r = yt.mcpSetFavorite(new JSONObject().put("type", "song").put("id", id).put("favorite", false));
        check(!r.isError && r.resultText.contains("is not in the YouTube Music favorites"),
                "mcpSetFavorite favorite=false（JSON boolean）移除");
        check(yt.mcpFavorites().resultText.contains("no YouTube Music favorites yet"), "移除後列表空");
        check(yt.mcpSetFavorite(new JSONObject().put("type", "bogus").put("id", id)).isError, "非法 type → 錯誤");
        r = yt.mcpSetFavorite(new JSONObject().put("type", "song"));
        check(r.isError && r.resultText.contains("missing required argument: id"), "mcpSetFavorite 缺 id");

        // 狀態：毫秒→秒；沒有歌時 JSON null 不會變 "null" 字串
        audio.statusJson = "{\"ok\":true,\"hasTrack\":true,\"playing\":true,\"positionMs\":65432,"
                + "\"durationMs\":239000,\"name\":\"Hello\",\"source\":\"youtube\","
                + "\"videoId\":\"aaaaaaaaaaa\",\"stopSeq\":3}";
        JSONObject st = new JSONObject(yt.mcpStatus().resultText);
        check(st.optBoolean("hasTrack") && st.optBoolean("playing") && st.optInt("positionSec") == 65
                && st.optInt("durationSec") == 239 && "aaaaaaaaaaa".equals(st.optString("videoId"))
                && "Hello".equals(st.optString("name")), "mcpStatus 有歌");
        audio.statusJson = "{\"ok\":true,\"hasTrack\":false,\"name\":null,\"source\":null,\"videoId\":null,"
                + "\"lastError\":null}";
        st = new JSONObject(yt.mcpStatus().resultText);
        check(!st.optBoolean("hasTrack", true) && !st.has("lastError") && !st.has("videoId"),
                "mcpStatus 冇歌：null 欄位唔輸出");
        audio.statusJson = "{\"ok\":true,\"hasTrack\":false,\"lastError\":\"MediaPlayer error -38\"}";
        st = new JSONObject(yt.mcpStatus().resultText);
        check("MediaPlayer error -38".equals(st.optString("lastError")), "mcpStatus 帶出最近一次播放錯誤");
    }

    /** self.media.get_lyrics 本體：目前播放歌／query 直接搜尋／title 歌手、negative cache、instrumental、LRC fallback。 */
    @SuppressWarnings("unchecked")
    private static void testMcpLyrics() throws Exception {
        AudioCenter audio = new AudioCenter();
        YouTubeMusicController yt = newController(new FakePrefs(), audio);
        Map<String, String> cache = (Map<String, String>) field(yt, "lyricsCache");
        Map<String, Long> miss = (Map<String, Long>) field(yt, "lyricsMiss");
        try {
            // 冇歌、冇參數 → 錯誤（唔上網）
            SonarCenter.McpResult r = yt.mcpLyrics(new JSONObject());
            check(r.isError && r.resultText.contains("no song is playing"), "mcpLyrics 冇歌 → 錯誤");
            // 只有 videoId 又唔係目前播放中嘅歌 → 冇歌名，唔上網
            r = yt.mcpLyrics(new JSONObject().put("videoId", "dQw4w9WgXcQ"));
            check(r.isError && r.resultText.contains("title is required"),
                    "mcpLyrics 只有 videoId 冇歌名 → 錯誤");

            // 預載快取：無參數 = 用目前播放中嘅歌（status 嘅 videoId／name／duration）
            cache.put("dQw4w9WgXcQ", new JSONObject()
                    .put("ok", true)
                    .put("title", "Never Gonna Give You Up")
                    .put("artist", "Rick Astley")
                    .put("album", "Whenever You Need Somebody")
                    .put("duration", 213)
                    .put("instrumental", false)
                    .put("plainLyrics", "Never gonna give you up\nNever gonna let you down")
                    .put("syncedLyrics", "[00:01.00]Never gonna give you up\n[00:03.00]Never gonna let you down")
                    .put("source", "lrclib.net").toString());
            audio.statusJson = "{\"ok\":true,\"hasTrack\":true,\"playing\":true,\"positionMs\":1000,"
                    + "\"durationMs\":213000,\"name\":\"Never Gonna Give You Up\",\"source\":\"youtube\","
                    + "\"videoId\":\"dQw4w9WgXcQ\",\"stopSeq\":1}";
            r = yt.mcpLyrics(new JSONObject());
            check(!r.isError, "mcpLyrics 無參數用目前播放歌 (got " + r.resultText + ")");
            JSONObject out = new JSONObject(r.resultText);
            check("Never Gonna Give You Up".equals(out.optString("title"))
                    && "Rick Astley".equals(out.optString("artist"))
                    && out.optString("plainLyrics").contains("Never gonna give you up")
                    && out.optInt("duration") == 213,
                    "mcpLyrics 回傳歌名／歌手／歌詞");

            // 只有 videoId 但同目前播放中嘅歌吻合 → 由 status 補歌名
            r = yt.mcpLyrics(new JSONObject().put("videoId", "dQw4w9WgXcQ"));
            check(!r.isError && r.resultText.contains("Never gonna give you up"),
                    "mcpLyrics 目前播放歌可以只傳 videoId");

            // title + artist（冇 videoId）→ cache key = title|artist
            cache.put("Test Song|Test Artist", new JSONObject()
                    .put("ok", true).put("title", "Test Song").put("artist", "Test Artist")
                    .put("album", "Test Album").put("duration", 200).put("instrumental", false)
                    .put("plainLyrics", "la la la").put("syncedLyrics", "").put("source", "lrclib.net")
                    .toString());
            r = yt.mcpLyrics(new JSONObject().put("title", "Test Song").put("artist", "Test Artist")
                    .put("album", "Test Album").put("duration", 200));
            check(!r.isError && "la la la".equals(new JSONObject(r.resultText).optString("plainLyrics")),
                    "mcpLyrics title/artist/album/duration 成功");

            // query 直接查 lrclib（唔經 YouTube）：命中快取即刻回
            cache.put("q|test query|0", new JSONObject()
                    .put("ok", true).put("title", "Query Song").put("artist", "Query Artist")
                    .put("album", "").put("duration", 180).put("instrumental", false)
                    .put("plainLyrics", "query lyrics").put("syncedLyrics", "")
                    .put("source", "lrclib.net").toString());
            r = yt.mcpLyrics(new JSONObject().put("query", "Test Query"));
            out = new JSONObject(r.resultText);
            check(!r.isError && "Query Song".equals(out.optString("title"))
                    && "query lyrics".equals(out.optString("plainLyrics")),
                    "mcpLyrics query 直接搜尋（cache key 細楷）");

            // query negative cache：即回 lyrics not found（唔上網、唔經 YouTube）
            miss.put("q|missing query|0", Long.valueOf(System.currentTimeMillis()));
            r = yt.mcpLyrics(new JSONObject().put("query", "Missing Query"));
            check(r.isError && "lyrics not found".equals(r.resultText),
                    "mcpLyrics query 找不到 → isError");

            // 找不到：negative cache 即回 lyrics not found，轉成 isError
            miss.put("missingVid00", Long.valueOf(System.currentTimeMillis()));
            r = yt.mcpLyrics(new JSONObject().put("videoId", "missingVid00").put("title", "Nope"));
            check(r.isError && "lyrics not found".equals(r.resultText), "mcpLyrics 找不到 → isError");

            // instrumental：冇歌詞文字、instrumental=true
            cache.put("instrVid001", new JSONObject().put("ok", true).put("title", "Interlude")
                    .put("artist", "Someone").put("album", "").put("duration", 60)
                    .put("instrumental", true).put("plainLyrics", "").put("syncedLyrics", "")
                    .put("source", "lrclib.net").toString());
            r = yt.mcpLyrics(new JSONObject().put("videoId", "instrVid001").put("title", "Interlude"));
            out = new JSONObject(r.resultText);
            check(!r.isError && out.optBoolean("instrumental") && !out.has("plainLyrics")
                    && !out.has("syncedLyrics"), "mcpLyrics 純音樂");

            // 只有 syncedLyrics：plainLyrics 由 LRC 剝時間標籤得出
            cache.put("lrcVid00001", new JSONObject().put("ok", true).put("title", "LRC Song")
                    .put("artist", "Singer").put("album", "").put("duration", 30)
                    .put("instrumental", false).put("plainLyrics", "")
                    .put("syncedLyrics", "[ar:Singer]\n[00:01.00]Line one\n"
                            + "[00:05.50][00:09.00]Line two\n[00:12.00]")
                    .put("source", "lrclib.net").toString());
            r = yt.mcpLyrics(new JSONObject().put("videoId", "lrcVid00001").put("title", "LRC Song"));
            out = new JSONObject(r.resultText);
            check(!r.isError && "Line one\nLine two".equals(out.optString("plainLyrics")),
                    "mcpLyrics LRC → plainLyrics (got " + out.optString("plainLyrics") + ")");

            // JSON null 欄位唔會變 "null" 字串
            audio.statusJson = "{\"ok\":true,\"hasTrack\":false,\"name\":null,\"source\":null,\"videoId\":null,"
                    + "\"lastError\":null}";
            r = yt.mcpLyrics(new JSONObject().put("query", JSONObject.NULL)
                    .put("title", JSONObject.NULL).put("videoId", JSONObject.NULL));
            check(r.isError && r.resultText.contains("no song is playing"),
                    "mcpLyrics JSON null 參數當缺席");
        } finally {
            yt.shutdown();
        }
    }

    public static void main(String[] args) throws Exception {
        testHelpers();
        testAlbumHeader();
        testAlbumArtistNotDescription();
        testPlaylistContinuation();
        testFavorites();
        testDownloadCancelAndLibrary();
        testPlaySequencing();
        testPlayDownloadedOffline();
        testLocaleRegionAndLibraryItems();
        testResolveBudget();
        testLyricsNegativeCache();
        testVersionOverride();
        testProxyRefresh();
        testMcpTools();
        testMcpLyrics();
        System.out.println("YouTubeMusicTest: " + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
