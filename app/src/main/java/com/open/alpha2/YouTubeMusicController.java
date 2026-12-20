package com.open.alpha2;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

/**
 * YouTube Music 搜尋／瀏覽／播放／下載（免登入）。
 *
 * <p>思路跟 Metrolist／InnerTubeX 的公開做法一樣：直接打 YouTube 的 InnerTube
 * {@code search}／{@code browse}／{@code player} endpoint，拿 {@code streamingData}
 * 裡面的 direct media URL，再交給 {@link AudioCenter} 的 MediaPlayer 播放。沒有
 * 載入 YouTube 的 web player，所以不會有廣告 renderer；也不需要 Google account。</p>
 *
 * <p>這部機的重點是「舊 Android + 舊 TLS」：所有 HTTPS 連線都用
 * {@link BundledCaSsl}（系統 CA ∪ 內建 Mozilla bundle）＋
 * {@link Tls12SocketFactory}。播放時不直接把 googlevideo URL 交給 MediaPlayer，
 * 而是經 {@link YouTubeAudioProxy} 的 loopback HTTP proxy，避開 MediaPlayer
 * 的舊 TLS stack。下載則由 app 自己寫入本機音樂資料夾。</p>
 *
 * <p>搜尋用 WEB_REMIX 的混合結果（歌曲／專輯／播放清單／歌手），不再只限
 * 「Songs」filter；點專輯／播放清單會再打 {@code browse} 取曲目，點歌手會取
 * 熱門歌曲＋專輯／播放清單。語言（hl）／地區（gl）／音質可在面板設定，存在
 * SharedPreferences。</p>
 *
 * <p>播放解析次序：</p>
 * <ol>
 *   <li>{@code VISIONOS 0.1} + visitorData：免 token，通常回 audio-only AAC
 *       （itag 140，128 kbps），音質／CPU 最好。</li>
 *   <li>{@code ANDROID 21.26.364}：免 token，回 progressive muxed itag 18
 *       （AAC 96 kbps + 360p video；MediaPlayer 只出聲）。</li>
 *   <li>{@code IOS_PRODUCER 0.10}：免 token 的後備，同樣是 itag 18。</li>
 * </ol>
 *
 * <p>不支援：需要登入的 age-restricted／部分 explicit／Premium-only 內容，
 * 以及需要 PO token 的 web client 路線。這些會回正常 error，不會假裝成功。</p>
 */
public final class YouTubeMusicController {
    private static final String TAG = "YouTubeMusic";

    private static final String MUSIC_ORIGIN = "https://music.youtube.com";
    private static final String YOUTUBE_ORIGIN = "https://www.youtube.com";

    // ---- InnerTube client profiles（YouTube 改版時只需要改這一組；全部集中在這裡）----
    // WEB_REMIX 版本亦可以不必重新 build，直接寫 SharedPreferences 覆寫（key＝PREF_WEB_REMIX_VERSION，
    // 格式 1.YYYYMMDD.NN.NN）；其他 client 版本字串連與 UA 一起在下面。
    private static final String WEB_REMIX_VERSION_DEFAULT = "1.20260707.12.00";
    private static final Pattern WEB_REMIX_VERSION_FORMAT =
            Pattern.compile("\\d{1,2}\\.\\d{8}\\.\\d{1,3}\\.\\d{1,3}");
    private static final String VISIONOS_CLIENT_VERSION = "0.1";
    private static final String ANDROID_CLIENT_VERSION = "21.26.364";
    private static final String IOS_PRODUCER_CLIENT_VERSION = "0.10";
    private static final String WEB_REMIX_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0";
    private static final String VISIONOS_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_6) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Version/17.5 Safari/605.1.15";
    private static final String ANDROID_UA =
            "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip";
    private static final String IOS_PRODUCER_UA =
            "com.google.ios.youtubeproducer/0.10 (iPhone16,2; U; CPU iOS 18_6_2 like Mac OS X;)";

    /** visitorData 由 search response 拿；兩小時後當過期，播放前會重新取一次。 */
    private static final long VISITOR_DATA_TTL_MS = 2 * 60 * 60 * 1000L;

    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int READ_TIMEOUT_MS = 12_000;
    private static final int DOWNLOAD_CONNECT_TIMEOUT_MS = 15_000;
    private static final int DOWNLOAD_READ_TIMEOUT_MS = 30_000;
    private static final int DOWNLOAD_BUFFER = 64 * 1024;
    private static final long DOWNLOAD_KEEP_MS = 10 * 60 * 1000L;
    private static final int DOWNLOAD_MAX_JOBS = 60;
    private static final long DOWNLOAD_MIN_FREE_BYTES = 5 * 1024 * 1024L;

    private static final String PREF_HL = "youtube_music_hl";
    private static final String PREF_GL = "youtube_music_gl";
    private static final String PREF_QUALITY = "youtube_music_quality";
    /** IP 偵測到的國家碼（與偵測時間）：重開機之後未連到網都仍然有上次的值。 */
    private static final String PREF_GL_DETECTED = "youtube_music_gl_detected";
    private static final String PREF_GL_DETECTED_AT = "youtube_music_gl_detected_at";
    private static final long REGION_TTL_MS = 6L * 60 * 60 * 1000;
    private static final long REGION_RETRY_MS = 5L * 60 * 1000;
    private static final String PREF_FAVORITES = "youtube_music_favorites_json";
    /** 最愛 JSON 解析失敗時，原文備份在這個 key（不再直接刪走）。 */
    private static final String PREF_FAVORITES_BACKUP = "youtube_music_favorites_corrupt_backup";
    private static final String PREF_WEB_REMIX_VERSION = "youtube_music_web_remix_version";
    private static final int FAVORITES_MAX = 200;
    // 寫入 SharedPreferences／轉發出去之前的長度上限（200 筆 × 無上限字串會令 prefs 脹到失控）
    private static final int FAV_TITLE_MAX = 200;
    private static final int FAV_NAME_MAX = 120;
    private static final int FAV_SUBTITLE_MAX = 200;
    private static final int FAV_DURATION_MAX = 12;
    private static final int FAV_THUMBNAIL_MAX = 500;
    private static final int QUERY_MAX_CHARS = 200;
    private static final int SUGGEST_QUERY_MAX_CHARS = 100;
    /** 一次 play request 由 resolve 到出聲的最長時間；三個 client 全部失敗最壞要等成分鐘，太長。 */
    private static final long RESOLVE_DEADLINE_MS = 25_000L;
    private static final int BROWSE_CONTINUATION_MAX_PAGES = 30;
    private static final long LYRICS_MISS_TTL_MS = 10 * 60 * 1000L;
    private static final int LYRICS_MISS_MAX = 60;
    private static final long LIBRARY_CACHE_MS = 2_000L;
    private static final Pattern DOWNLOADED_ID_IN_NAME =
            Pattern.compile("\\[([A-Za-z0-9_-]{11})\\]\\.[A-Za-z0-9]+$");
    private static final int SUGGESTION_LIMIT = 8;
    private static final int LYRICS_CACHE_MAX = 30;
    /** LRC 時間標籤：[mm:ss]、[mm:ss.xx] 或 [mm:ss:xx]。 */
    private static final Pattern LRC_TIME_TAG =
            Pattern.compile("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?\\]");

    private static final String QUALITY_AUTO = "auto";
    private static final String QUALITY_HIGH = "high";
    private static final String QUALITY_MEDIUM = "medium";
    private static final String QUALITY_LOW = "low";
    private static final String QUALITY_BEST = "best";

    /** 搜尋結果第二欄的類型標籤（不與 hl 會出不同語言）。只用來剝走標籤，
     *  分類本身靠 browseId／videoId 結構，不靠文字。 */
    private static final Set<String> TYPE_LABELS = new HashSet<String>(Arrays.asList(
            "song", "songs", "video", "videos", "album", "albums", "single", "singles",
            "ep", "playlist", "playlists", "artist", "artists", "profile", "chart",
            "podcast", "podcasts", "episode", "episodes",
            "歌曲", "歌", "影片", "视频", "專輯", "专辑", "單曲", "单曲",
            "播放清單", "播放列表", "藝人", "艺术家", "個人資料", "个人资料",
            "排行榜", "播客", "單集", "单集", "動画", "アルバム", "シングル",
            "プレイリスト", "アーティスト", "プロフィール", "チャート",
            "ポッドキャスト", "エピソード", "동영상", "앨범", "싱글",
            "재생목록", "아티스트", "프로필", "차트", "팟캐스트", "에피소드",
            "canción", "álbum", "lista de reproducción", "artista", "perfil", "vídeo",
            "chanson", "liste de lecture", "artiste", "profil", "vidéo",
            "canzone", "música", "video", "playlist", "artista", "profilo",
            "песня", "альбом", "плейлист", "исполнитель", "профиль", "видео"));

    /** Podcast 單集類型標籤；有 videoId 但不想當歌放入歌曲清單。 */
    private static final Set<String> EPISODE_LABELS = new HashSet<String>(Arrays.asList(
            "單集", "单集", "episode", "episodes", "エピソード", "에피소드",
            "episodio", "episodios", "épisode", "épisodes", "folge", "aflevering"));

    private final AudioCenter audioCenter;
    private final YouTubeAudioProxy proxy = new YouTubeAudioProxy();
    private final SharedPreferences prefs;

    private final ExecutorService downloadExecutor;
    private final Object downloadLock = new Object();
    private final Map<String, DownloadJob> downloadJobs = new LinkedHashMap<String, DownloadJob>();
    private final AtomicLong downloadSeq = new AtomicLong();

    /** 我的最愛（SharedPreferences JSON array）；讀寫都要 synchronized。 */
    private final Object favoritesLock = new Object();

    /** 最新 play request 的序號：resolve 期間有更新的 play／stop 就放棄舊那個（不要覆蓋新歌）。 */
    private final AtomicLong playSeq = new AtomicLong();
    private final Object playLock = new Object();

    /** 找不到歌詞的短期 negative cache：videoId／title|artist -> 時間（避免每次都打兩個 lrclib request）。 */
    private final Map<String, Long> lyricsMiss = new LinkedHashMap<String, Long>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > LYRICS_MISS_MAX;
        }
    };

    private volatile long libraryCachedAtMs;
    private volatile JSONArray libraryCached = new JSONArray();
    private volatile JSONArray libraryItemsCached = new JSONArray();
    private static final int LIBRARY_ITEMS_MAX = 500;

    /** 歌詞快取：videoId -> lyricsResponse JSON 字串（LRU，最多 30 首）。 */
    private final Map<String, String> lyricsCache = new LinkedHashMap<String, String>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > LYRICS_CACHE_MAX;
        }
    };

    private volatile String visitorData;
    /** 上次 resolve 成功的 client（0=VISIONOS／1=ANDROID／2=IOS_PRODUCER），下次先試它。 */
    private volatile int lastGoodClient = 0;
    private volatile long visitorDataAtMs;
    private volatile String hlSetting;
    private volatile String glSetting;
    /** 由 IP 偵測到的國家碼（"" ＝未知；未知時不送 gl，等 YouTube 自己按 IP 判斷）。 */
    private volatile String detectedGl = "";
    private volatile long detectedGlAtMs;
    private volatile long regionAttemptMs;
    private final AtomicBoolean regionInFlight = new AtomicBoolean();
    private volatile RegionDetector regionDetector = new IpRegionDetector();
    private volatile String qualitySetting;
    private volatile String webRemixVersion = WEB_REMIX_VERSION_DEFAULT;

    /** resolve 期間用來查「這個請求還有沒有人要」。 */
    interface Cancel {
        boolean cancelled();
    }

    /** 測試 seam：取代真正的網絡 resolve（生產環境永遠是 null）。 */
    interface StreamResolver {
        ResolvedStream resolve(String videoId, boolean preferAac, Cancel cancel)
                throws IOException, JSONException;
    }

    private volatile StreamResolver streamResolver;

    void setStreamResolverForTest(StreamResolver resolver) {
        this.streamResolver = resolver;
    }

    public YouTubeMusicController(Context context, AudioCenter audioCenter) {
        this.audioCenter = audioCenter;
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE);
        this.hlSetting = normalizeHl(prefs.getString(PREF_HL, ""));
        this.glSetting = normalizeGl(prefs.getString(PREF_GL, ""));
        this.detectedGl = normalizeGl(prefs.getString(PREF_GL_DETECTED, ""));
        this.detectedGlAtMs = prefs.getLong(PREF_GL_DETECTED_AT, 0L);
        this.qualitySetting = normalizeQuality(prefs.getString(PREF_QUALITY, QUALITY_AUTO));
        String versionOverride = prefs.getString(PREF_WEB_REMIX_VERSION, "");
        if (versionOverride != null && WEB_REMIX_VERSION_FORMAT.matcher(versionOverride.trim()).matches()) {
            this.webRemixVersion = versionOverride.trim();
        }
        this.downloadExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "YouTubeDownload");
                t.setDaemon(true);
                return t;
            }
        });
        cleanupStaleParts();
    }

    public static final class Song {
        public final String videoId;
        public final String title;
        public final String artist;
        public final String album;
        public final String durationText;
        public final String thumbnailUrl;
        public final int durationSeconds;

        Song(String videoId, String title, String artist, String album, String durationText,
                String thumbnailUrl, int durationSeconds) {
            this.videoId = videoId;
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.durationText = durationText;
            this.thumbnailUrl = thumbnailUrl;
            this.durationSeconds = durationSeconds;
        }
    }

    public static final class Collection {
        public final String browseId;
        public final String title;
        public final String subtitle;
        public final String thumbnailUrl;
        public final String kind; // 專輯／播放清單／藝人

        Collection(String browseId, String title, String subtitle, String thumbnailUrl, String kind) {
            this.browseId = browseId;
            this.title = title;
            this.subtitle = subtitle;
            this.thumbnailUrl = thumbnailUrl;
            this.kind = kind;
        }
    }

    private static final class SearchResults {
        final List<Song> songs = new ArrayList<Song>();
        final List<Collection> albums = new ArrayList<Collection>();
        final List<Collection> playlists = new ArrayList<Collection>();
        final List<Collection> artists = new ArrayList<Collection>();
    }

    static final class BrowseResult {
        String browseId;
        String kind;
        String title;
        String subtitle;
        String thumbnailUrl;
        /** 長播放清單分頁 token（下一批）；null＝沒有更多。 */
        String continuation;
        /** 分頁上限到了但仍然有更多。 */
        boolean truncated;
        final Set<String> seenSongIds = new HashSet<String>();
        final List<Song> songs = new ArrayList<Song>();
        final List<Collection> albums = new ArrayList<Collection>();
        final List<Collection> playlists = new ArrayList<Collection>();
        final List<Collection> artists = new ArrayList<Collection>();
    }

    private static final class Format {
        final String url;
        final String mimeType;
        final int itag;
        final int bitrate;

        Format(String url, String mimeType, int itag, int bitrate) {
            this.url = url;
            this.mimeType = mimeType;
            this.itag = itag;
            this.bitrate = bitrate;
        }
    }

    static final class ResolvedStream {
        final String url;
        final String title;
        final String userAgent;
        final String extension;
        final String client;
        final int durationSeconds;
        final int itag;
        final int bitrate;
        final String mimeType;

        ResolvedStream(String url, String title, String userAgent, String extension, String client,
                int durationSeconds, int itag, int bitrate, String mimeType) {
            this.url = url;
            this.title = title;
            this.userAgent = userAgent;
            this.extension = extension;
            this.client = client;
            this.durationSeconds = durationSeconds;
            this.itag = itag;
            this.bitrate = bitrate;
            this.mimeType = mimeType;
        }
    }

    private static final class DownloadJob {
        final String jobId;
        final String videoId;
        final String title;
        final String artist;
        final long createdAt;
        volatile String state = "queued"; // 已排隊／下載中／完成／錯誤
        volatile long bytes;
        volatile long totalBytes = -1;
        volatile String filename;
        volatile String error;
        volatile boolean alreadyExists;
        volatile long finishedAt;
        volatile boolean cancelRequested;

        DownloadJob(String jobId, String videoId, String title, String artist) {
            this.jobId = jobId;
            this.videoId = videoId;
            this.title = title == null ? "" : title;
            this.artist = artist == null ? "" : artist;
            this.createdAt = System.currentTimeMillis();
        }
    }

    // ---------------------------------------------------------------------
    // HTTP endpoints（由 ApiDispatcher 薄 delegate）
    // ---------------------------------------------------------------------

    public HttpServer.ApiResponse searchResponse(Map<String, String> query) {
        String q;
        try {
            q = ApiValidator.require(query, "q").trim();
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(e.getMessage()));
        }
        if (q.isEmpty()) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse("q is required"));
        }
        q = clip(q, QUERY_MAX_CHARS);
        try {
            SearchResults results = search(q);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("query", q);
            out.put("songs", songsJson(results.songs));
            out.put("albums", collectionsJson(results.albums));
            out.put("playlists", collectionsJson(results.playlists));
            out.put("artists", collectionsJson(results.artists));
            return HttpServer.ApiResponse.ok(out.toString());
        } catch (Exception e) {
            Log.w(TAG, "search failed: " + q, e);
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(
                    "YouTube search failed: " + describe(e)));
        }
    }

    public HttpServer.ApiResponse browseResponse(Map<String, String> query) {
        String browseId;
        try {
            browseId = ApiValidator.require(query, "browseId").trim();
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(e.getMessage()));
        }
        if (!isBrowseId(browseId)) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse("invalid browseId"));
        }
        try {
            BrowseResult result = browse(browseId);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("browseId", result.browseId);
            out.put("kind", result.kind);
            out.put("title", result.title);
            out.put("subtitle", result.subtitle);
            out.put("thumbnail", result.thumbnailUrl);
            if (result.truncated) out.put("truncated", true);
            out.put("songs", songsJson(result.songs));
            out.put("albums", collectionsJson(result.albums));
            out.put("playlists", collectionsJson(result.playlists));
            out.put("artists", collectionsJson(result.artists));
            return HttpServer.ApiResponse.ok(out.toString());
        } catch (Exception e) {
            Log.w(TAG, "browse failed: " + browseId, e);
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(
                    "YouTube browse failed: " + describe(e)));
        }
    }

    public HttpServer.ApiResponse settingsResponse() {
        try {
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("hl", effectiveHl());
            out.put("gl", effectiveGl());
            out.put("quality", qualitySetting);
            // 語言跟 Android 系統、地區跟 IP；只有手動設過才是 "manual"（舊版儲存的值）。
            out.put("hlSource", hlSetting.isEmpty() ? "android" : "manual");
            out.put("glSource", !glSetting.isEmpty() ? "manual" : (!detectedGl.isEmpty() ? "ip" : "ip-pending"));
            out.put("systemLocale", systemLocale().toLanguageTag());
            out.put("hlSetting", hlSetting);
            out.put("glSetting", glSetting);
            out.put("qualitySetting", qualitySetting);
            return HttpServer.ApiResponse.ok(out.toString());
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(describe(e)));
        }
    }

    public HttpServer.ApiResponse settingsSetResponse(Map<String, String> query) {
        String hl = ApiValidator.optionalNullable(query, "hl");
        String gl = ApiValidator.optionalNullable(query, "gl");
        String quality = ApiValidator.optionalNullable(query, "quality");

        if (hl != null) {
            String trimmed = hl.trim();
            if (!trimmed.isEmpty() && !"auto".equalsIgnoreCase(trimmed) && !isValidHl(trimmed)) {
                return HttpServer.ApiResponse.ok(JsonUtil.okFalse("invalid hl"));
            }
        }
        if (gl != null) {
            String trimmed = gl.trim();
            if (!trimmed.isEmpty() && !"auto".equalsIgnoreCase(trimmed) && !isValidGl(trimmed)) {
                return HttpServer.ApiResponse.ok(JsonUtil.okFalse("invalid gl"));
            }
        }
        if (quality != null) {
            String trimmed = quality.trim().toLowerCase(Locale.US);
            if (!isValidQuality(trimmed)) {
                return HttpServer.ApiResponse.ok(JsonUtil.okFalse("invalid quality"));
            }
        }

        SharedPreferences.Editor editor = prefs.edit();
        if (hl != null) {
            hlSetting = normalizeHl(hl);
            editor.putString(PREF_HL, hlSetting);
        }
        if (gl != null) {
            glSetting = normalizeGl(gl);
            editor.putString(PREF_GL, glSetting);
        }
        if (quality != null) {
            qualitySetting = normalizeQuality(quality);
            editor.putString(PREF_QUALITY, qualitySetting);
        }
        editor.apply();
        return settingsResponse();
    }

    // ---------------------------------------------------------------------
    // Favorites storage（與電台收藏一樣：機身 SharedPreferences，多瀏覽器共用）
    // ---------------------------------------------------------------------

    private static boolean isFavoriteType(String type) {
        return "song".equals(type) || "album".equals(type)
                || "playlist".equals(type) || "artist".equals(type);
    }

    /** 讀出收藏（內部用，呼叫方自行 synchronized(favoritesLock)）。 */
    private List<JSONObject> loadFavoritesLocked() {
        List<JSONObject> out = new ArrayList<JSONObject>();
        String raw;
        try {
            raw = prefs.getString(PREF_FAVORITES, "[]");
        } catch (Throwable t) {
            return out;
        }
        if (raw == null || raw.trim().isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String type = o.optString("type", "");
                String id = o.optString("id", "");
                if (!isFavoriteType(type) || id.isEmpty()) continue;
                out.add(o);
            }
        } catch (Exception e) {
            // 解析失敗不再刪走：原文備份落另一個 key（下次成功 save 會覆蓋主 key，備份仍在可人手救回）。
            Log.w(TAG, "favorites parse failed, raw kept in backup key", e);
            try {
                prefs.edit().putString(PREF_FAVORITES_BACKUP, raw).commit();
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** commit() 而不是 apply()：寫入失敗要給 caller 知，不要回 ok:true 假裝成功。 */
    private boolean saveFavoritesLocked(List<JSONObject> list) {
        try {
            JSONArray arr = new JSONArray();
            int cap = Math.min(list.size(), FAVORITES_MAX);
            for (int i = 0; i < cap; i++) arr.put(list.get(i));
            return prefs.edit().putString(PREF_FAVORITES, arr.toString()).commit();
        } catch (Throwable t) {
            Log.w(TAG, "favorites save failed", t);
            return false;
        }
    }

    private static JSONArray favoritesJson(List<JSONObject> list) {
        JSONArray arr = new JSONArray();
        for (JSONObject o : list) arr.put(o);
        return arr;
    }

    /** 按 code point 截斷（不會斬開 surrogate pair），null 當空字串。 */
    static String clip(String value, int maxChars) {
        String v = value == null ? "" : value.trim();
        if (v.length() <= maxChars) return v;
        int end = maxChars;
        if (Character.isHighSurrogate(v.charAt(end - 1))) end--;
        return v.substring(0, end).trim();
    }

    /** 只接受 https 縮圖 URL（長度有限）；其他一律當沒有，免得 prefs 存入任意字串。 */
    static String sanitizeThumbnail(String value) {
        String v = value == null ? "" : value.trim();
        if (v.length() > FAV_THUMBNAIL_MAX) return "";
        if (!v.regionMatches(true, 0, "https://", 0, 8)) return "";
        return v;
    }

    /** 對外 log 用：去走 query（googlevideo URL 帶 signed token／IP），只留 scheme://host/path。 */
    static String redactUrl(String urlStr) {
        try {
            URL u = new URL(urlStr);
            return u.getProtocol() + "://" + u.getHost() + u.getPath();
        } catch (Exception e) {
            return "(url)";
        }
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    // ---------------------------------------------------------------------
    // Lyrics（直接打 lrclib.net：免登入、免 YouTube API；先 /api/get，不中再 /api/search；
    // 自由文字 query 就直接 /api/search?q=...）
    // ---------------------------------------------------------------------

    private static JSONObject fetchLyrics(String title, String artist, String album, int duration)
            throws IOException, JSONException {
        if (title.isEmpty()) return null;

        // lrclib /api/get 一定要有 artist_name；冇歌手就直接行 /api/search（按歌名搵），
        // 唔好白白打一個必定 400 嘅 request（lrclib 有 rate limit）。
        if (!artist.isEmpty()) {
            StringBuilder getQuery = new StringBuilder();
            appendQueryParam(getQuery, "track_name", title);
            appendQueryParam(getQuery, "artist_name", artist);
            appendQueryParam(getQuery, "album_name", album);
            if (duration > 0) appendQueryParam(getQuery, "duration", String.valueOf(duration));
            String getUrl = "https://lrclib.net/api/get"
                    + (getQuery.length() > 0 ? "?" + getQuery : "");
            try {
                JSONObject direct = new JSONObject(getJson("youtube-lyrics", getUrl, lyricsHeaders()));
                JSONObject out = lyricsJson(direct);
                if (out != null) return out;
            } catch (IOException e) {
                Log.d(TAG, "lyrics get failed, trying search: " + describe(e));
            }
        }

        JSONObject found = searchLyrics(title, artist, album, duration);
        // 歌手／專輯名可能是解析出來的雜訊（例如 featuring 字串）：帶住它們找不到就退回只是用歌名找。
        if (found == null && (!artist.isEmpty() || !album.isEmpty())) {
            found = searchLyrics(title, "", "", duration);
        }
        return found;
    }

    /** 評分同 searchLyrics 一樣（歌詞存在 + 時長接近 + 歌手／專輯吻合）。 */
    private static int scoreLyricsCandidate(JSONObject o, String artist, String album, int duration) {
        int score = 100; // 呼叫前已確保有 plain／synced 或 instrumental
        if (duration > 0) {
            int d = o.optInt("duration", 0);
            if (d > 0) {
                int diff = Math.abs(d - duration);
                if (diff <= 3) score += 50;
                else if (diff <= 8) score += 20;
                else if (diff > 30) score -= 20;
            }
        }
        if (!album.isEmpty() && album.equalsIgnoreCase(o.optString("albumName", ""))) score += 10;
        if (!artist.isEmpty() && artist.equalsIgnoreCase(o.optString("artistName", ""))) score += 10;
        return score;
    }

    private static JSONObject searchLyrics(String title, String artist, String album, int duration)
            throws IOException, JSONException {
        StringBuilder searchQuery = new StringBuilder();
        appendQueryParam(searchQuery, "track_name", title);
        appendQueryParam(searchQuery, "artist_name", artist);
        appendQueryParam(searchQuery, "album_name", album);
        String searchUrl = "https://lrclib.net/api/search"
                + (searchQuery.length() > 0 ? "?" + searchQuery : "");
        JSONArray arr = new JSONArray(getJson("youtube-lyrics-search", searchUrl, lyricsHeaders()));
        JSONObject best = null;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String plain = o.optString("plainLyrics", "");
            String synced = o.optString("syncedLyrics", "");
            if (plain.isEmpty() && synced.isEmpty() && !o.optBoolean("instrumental", false)) continue;
            int score = scoreLyricsCandidate(o, artist, album, duration);
            if (score > bestScore) {
                bestScore = score;
                best = o;
            }
        }
        return best != null ? lyricsJson(best) : null;
    }

    /** 直接打 lrclib /api/search?q=...（唔經 YouTube），按 q 字詞吻合度＋時長揀最合適嗰條。 */
    private static JSONObject searchLyricsByQuery(String q, int duration)
            throws IOException, JSONException {
        if (q == null || q.trim().isEmpty()) return null;
        StringBuilder searchQuery = new StringBuilder();
        appendQueryParam(searchQuery, "q", q);
        String searchUrl = "https://lrclib.net/api/search?" + searchQuery;
        JSONArray arr = new JSONArray(getJson("lyrics-search-q", searchUrl, lyricsHeaders()));
        String qLower = q.toLowerCase(Locale.US);
        String[] tokens = qLower.split("\\s+");
        JSONObject best = null;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String plain = o.optString("plainLyrics", "");
            String synced = o.optString("syncedLyrics", "");
            if (plain.isEmpty() && synced.isEmpty() && !o.optBoolean("instrumental", false)) continue;
            int score = scoreLyricsCandidate(o, "", "", duration);
            String track = o.optString("trackName", "").toLowerCase(Locale.US);
            String artist = o.optString("artistName", "").toLowerCase(Locale.US);
            String album = o.optString("albumName", "").toLowerCase(Locale.US);
            String hay = track + " " + artist + " " + album;
            if (!track.isEmpty() && qLower.contains(track)) score += 30;
            if (!artist.isEmpty() && qLower.contains(artist)) score += 30;
            for (int t = 0; t < tokens.length; t++) {
                if (!tokens[t].isEmpty() && hay.contains(tokens[t])) score += 20;
            }
            if (score > bestScore) {
                bestScore = score;
                best = o;
            }
        }
        return best != null ? lyricsJson(best) : null;
    }

    private static JSONObject lyricsJson(JSONObject o) throws JSONException {
        if (o == null) return null;
        String plain = o.optString("plainLyrics", "");
        String synced = o.optString("syncedLyrics", "");
        boolean instrumental = o.optBoolean("instrumental", false);
        if (plain.isEmpty() && synced.isEmpty() && !instrumental) return null;
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("title", o.optString("trackName", ""));
        out.put("artist", o.optString("artistName", ""));
        out.put("album", o.optString("albumName", ""));
        out.put("duration", o.optInt("duration", 0));
        out.put("instrumental", instrumental);
        out.put("plainLyrics", plain);
        out.put("syncedLyrics", synced);
        out.put("source", "lrclib.net");
        return out;
    }

    /** 由 LRC 同步歌詞剝走時間標籤，得出可以照讀嘅純文字（metadata 行自動略過）。 */
    private static String lrcToPlain(String lrc) {
        if (lrc == null || lrc.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        for (String raw : lrc.split("\\r?\\n")) {
            Matcher m = LRC_TIME_TAG.matcher(raw);
            int last = 0;
            boolean timed = false;
            StringBuilder text = new StringBuilder();
            while (m.find()) {
                text.append(raw, last, m.start());
                last = m.end();
                timed = true;
            }
            if (!timed) continue; // [ar:...] 之類 metadata／空行
            text.append(raw.substring(last));
            String line = text.toString().trim();
            if (line.isEmpty()) continue;
            if (out.length() > 0) out.append('\n');
            out.append(line);
        }
        return out.toString();
    }

    private static Map<String, String> lyricsHeaders() {
        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("Accept", "application/json");
        headers.put("User-Agent", "OpenAlpha2-Robot/1.0 (Android)");
        return headers;
    }

    private static void appendQueryParam(StringBuilder sb, String key, String value) {
        if (value == null || value.trim().isEmpty()) return;
        try {
            if (sb.length() > 0) sb.append('&');
            sb.append(java.net.URLEncoder.encode(key, "UTF-8"))
                    .append('=')
                    .append(java.net.URLEncoder.encode(value.trim(), "UTF-8"));
        } catch (Exception ignored) {
        }
    }

    /** 令仍在 resolve 中的 play request 作廢（停播／開其他來源前叫）。 */
    public void cancelPendingPlay() {
        playSeq.incrementAndGet();
    }

    /** audio/youtube/stop、audio/local_music/stop：先作廢未完成的 play，再停。 */
    public HttpServer.ApiResponse stopResponse() {
        cancelPendingPlay();
        return audioCenter.localMusicStop();
    }

    private static HttpServer.ApiResponse supersededResponse() throws JSONException {
        JSONObject out = new JSONObject();
        out.put("ok", false);
        out.put("error", "superseded by a newer request");
        out.put("superseded", true);
        return HttpServer.ApiResponse.ok(out.toString());
    }

    private YouTubeAudioProxy.Refresher proxyRefresher() {
        return new YouTubeAudioProxy.Refresher() {
            @Override
            public YouTubeAudioProxy.Upstream refresh(String videoId) throws IOException {
                try {
                    ResolvedStream fresh = resolve(videoId, false, null);
                    return new YouTubeAudioProxy.Upstream(fresh.url, fresh.userAgent, fresh.extension);
                } catch (JSONException e) {
                    throw new IOException(describe(e));
                }
            }
        };
    }

    public HttpServer.ApiResponse playResponse(Map<String, String> query) {
        String videoId;
        try {
            videoId = ApiValidator.require(query, "videoId").trim();
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(e.getMessage()));
        }
        if (!isVideoId(videoId)) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse("invalid videoId"));
        }
        String titleHint = ApiValidator.optionalNullable(query, "title");
        final long seq = playSeq.incrementAndGet();
        Cancel superseded = new Cancel() {
            @Override
            public boolean cancelled() {
                return playSeq.get() != seq;
            }
        };
        try {
            // 已經下載了的歌：直接播本機檔案，不必再 resolve／上網串流（開播即時，亦不吃流量）。
            // source 仍然是 "youtube"，歌詞、上／下一首、高亮的邏輯全部照舊。
            File local = findDownloadedFile(videoId);
            if (local != null && local.length() > 0) {
                int durationHint = 0;
                try {
                    durationHint = ApiValidator.optionalIntRange(query, "durationSeconds", 0, 86_400, 0);
                } catch (Exception ignored) {
                    // 前端傳來的歌長只是校正用，格式錯就當沒有。
                }
                String localTitle = (titleHint != null && !titleHint.trim().isEmpty())
                        ? titleHint.trim() : videoId;
                boolean localStarted;
                synchronized (playLock) {
                    if (superseded.cancelled()) return supersededResponse();
                    localStarted = audioCenter.playYouTubeStream(local.getAbsolutePath(), localTitle,
                            videoId, durationHint);
                }
                if (localStarted) {
                    Log.i(TAG, "play " + videoId + ": downloaded file " + local.getName());
                    JSONObject out = new JSONObject();
                    out.put("ok", true);
                    out.put("playing", localTitle);
                    out.put("videoId", videoId);
                    out.put("source", "youtube");
                    out.put("offline", true);
                    out.put("filename", local.getName());
                    out.put("durationSeconds", durationHint);
                    return HttpServer.ApiResponse.ok(out.toString());
                }
                Log.w(TAG, "downloaded file failed to start, falling back to streaming: " + local.getName());
            }
            long playT0 = System.currentTimeMillis();
            ResolvedStream stream = resolve(videoId, false, superseded);
            long resolveMs = System.currentTimeMillis() - playT0;
            Log.i(TAG, "play " + videoId + ": resolve " + resolveMs + "ms via " + stream.client);
            String title = (titleHint != null && !titleHint.trim().isEmpty())
                    ? titleHint.trim()
                    : (stream.title != null && !stream.title.isEmpty() ? stream.title : videoId);
            boolean started;
            synchronized (playLock) {
                // check-and-play 要在同一把鎖：否則兩個 request 都過了檢查，後完成那個照樣蓋走新歌。
                if (superseded.cancelled()) return supersededResponse();
                String proxyUrl = proxy.register(stream.url, stream.userAgent, stream.extension,
                        videoId, proxyRefresher());
                started = audioCenter.playYouTubeStream(proxyUrl, title, videoId, stream.durationSeconds);
            }
            if (!started) {
                return HttpServer.ApiResponse.ok(
                        JsonUtil.okFalse("MediaPlayer could not start this stream"));
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("playing", title);
            out.put("videoId", videoId);
            out.put("source", "youtube");
            out.put("client", stream.client);
            out.put("itag", stream.itag);
            out.put("bitrate", stream.bitrate);
            out.put("mimeType", stream.mimeType);
            out.put("quality", qualitySetting);
            out.put("durationSeconds", stream.durationSeconds);
            out.put("resolveMs", resolveMs);
            return HttpServer.ApiResponse.ok(out.toString());
        } catch (Exception e) {
            if (superseded.cancelled()) {
                try {
                    return supersededResponse();
                } catch (JSONException ignored) {
                }
            }
            Log.w(TAG, "play failed: " + videoId, e);
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(
                    "YouTube playback failed: " + describe(e)));
        }
    }
    public HttpServer.ApiResponse downloadResponse(Map<String, String> query) {
        String videoId;
        try {
            videoId = ApiValidator.require(query, "videoId").trim();
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(e.getMessage()));
        }
        if (!isVideoId(videoId)) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse("invalid videoId"));
        }
        String title = clip(ApiValidator.optionalNullable(query, "title"), FAV_TITLE_MAX);
        String artist = clip(ApiValidator.optionalNullable(query, "artist"), FAV_NAME_MAX);
        try {
            File existing = findDownloadedFile(videoId);
            if (existing != null) {
                DownloadJob job = new DownloadJob(nextJobId(), videoId, title, artist);
                job.state = "done";
                job.filename = existing.getName();
                job.alreadyExists = true;
                job.bytes = existing.length();
                job.totalBytes = job.bytes;
                job.finishedAt = System.currentTimeMillis();
                synchronized (downloadLock) {
                    downloadJobs.put(job.jobId, job);
                    cleanupJobsLocked();
                }
                return downloadStartJson(job);
            }
            synchronized (downloadLock) {
                DownloadJob active = findActiveJobLocked(videoId);
                if (active != null) {
                    return downloadStartJson(active);
                }
                DownloadJob job = new DownloadJob(nextJobId(), videoId, title, artist);
                downloadJobs.put(job.jobId, job);
                cleanupJobsLocked();
                downloadExecutor.execute(new DownloadTask(job));
                return downloadStartJson(job);
            }
        } catch (Exception e) {
            Log.w(TAG, "download start failed: " + videoId, e);
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(
                    "YouTube download failed: " + describe(e)));
        }
    }

    /**
     * 取消排隊中／下載中的工作：jobId、videoId 或 all=true 選其一。
     * queued 立即變 cancelled；downloading 在下一個 buffer 邊界中止並刪走 .part。
     */
    public HttpServer.ApiResponse downloadCancelResponse(Map<String, String> query) {
        String jobId = trimToEmpty(ApiValidator.optionalNullable(query, "jobId"));
        String videoId = trimToEmpty(ApiValidator.optionalNullable(query, "videoId"));
        boolean all = "true".equalsIgnoreCase(trimToEmpty(ApiValidator.optionalNullable(query, "all")));
        if (jobId.isEmpty() && videoId.isEmpty() && !all) {
            return HttpServer.ApiResponse.ok(
                    JsonUtil.okFalse("jobId, videoId or all=true is required"));
        }
        int cancelled = 0;
        long now = System.currentTimeMillis();
        synchronized (downloadLock) {
            for (DownloadJob job : downloadJobs.values()) {
                boolean active = "queued".equals(job.state) || "downloading".equals(job.state);
                if (!active) continue;
                if (!(all || jobId.equals(job.jobId) || videoId.equals(job.videoId))) continue;
                job.cancelRequested = true;
                if ("queued".equals(job.state)) {
                    job.state = "cancelled";
                    job.finishedAt = now;
                }
                cancelled++;
            }
        }
        try {
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("cancelled", cancelled);
            return HttpServer.ApiResponse.ok(out.toString());
        } catch (JSONException e) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(describe(e)));
        }
    }

    /** 本機音樂資料夾裡面已下載的 videoId（靠檔名的 [videoId] 標記；short cache）。 */
    private JSONArray downloadedLibraryIds() {
        scanLibrary();
        return libraryCached;
    }

    /** 已下載清單（新→舊）：檔名 "Artist - Title [id].ext" 拆回歌手／歌名，給「已下載」清單顯示。 */
    private JSONArray downloadedLibraryItems() {
        scanLibrary();
        return libraryItemsCached;
    }

    private synchronized void scanLibrary() {
        long now = System.currentTimeMillis();
        if (now - libraryCachedAtMs < LIBRARY_CACHE_MS) return;
        JSONArray ids = new JSONArray();
        List<File> found = new ArrayList<File>();
        File[] files = AudioCenter.LOCAL_MUSIC_DIR.listFiles();
        Set<String> seen = new HashSet<String>();
        if (files != null) {
            for (File f : files) {
                if (!f.isFile()) continue;
                Matcher m = DOWNLOADED_ID_IN_NAME.matcher(f.getName());
                if (m.find() && seen.add(m.group(1))) {
                    ids.put(m.group(1));
                    found.add(f);
                }
            }
        }
        Collections.sort(found, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        JSONArray items = new JSONArray();
        for (File f : found) {
            if (items.length() >= LIBRARY_ITEMS_MAX) break;
            try {
                items.put(libraryItemJson(f));
            } catch (JSONException ignored) {
            }
        }
        libraryCached = ids;
        libraryItemsCached = items;
        libraryCachedAtMs = now;
    }

    private static JSONObject libraryItemJson(File f) throws JSONException {
        String name = f.getName();
        Matcher m = DOWNLOADED_ID_IN_NAME.matcher(name);
        String id = m.find() ? m.group(1) : "";
        String base = m.reset().find() ? name.substring(0, m.start()).trim() : name;
        String artist = "";
        String title = base;
        int dash = base.indexOf(" - ");
        if (dash > 0) {
            artist = base.substring(0, dash).trim();
            title = base.substring(dash + 3).trim();
        }
        if (title.isEmpty()) title = id;
        JSONObject o = new JSONObject();
        o.put("videoId", id);
        o.put("title", title);
        o.put("artist", artist);
        o.put("filename", name);
        o.put("size", f.length());
        o.put("addedAt", f.lastModified());
        return o;
    }

    public HttpServer.ApiResponse downloadStatusResponse() {
        return downloadStatusResponse(new HashMap<String, String>());
    }

    public HttpServer.ApiResponse downloadStatusResponse(Map<String, String> query) {
        try {
            JSONArray jobs = new JSONArray();
            synchronized (downloadLock) {
                cleanupJobsLocked();
                for (DownloadJob job : downloadJobs.values()) {
                    jobs.put(jobJson(job));
                }
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("jobs", jobs);
            out.put("library", downloadedLibraryIds());
            // items=1：連歌名／歌手一起回（「已下載」清單用；status 輪詢不帶，省流量）。
            if (query != null && "1".equals(query.get("items"))) {
                out.put("libraryItems", downloadedLibraryItems());
            }
            return HttpServer.ApiResponse.ok(out.toString());
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(describe(e)));
        }
    }

    // ---------------------------------------------------------------------
    // 搜尋建議／我的最愛／歌詞
    // ---------------------------------------------------------------------

    public HttpServer.ApiResponse suggestResponse(Map<String, String> query) {
        String q;
        try {
            q = ApiValidator.require(query, "q").trim();
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(e.getMessage()));
        }
        if (q.isEmpty()) {
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"suggestions\":[]}");
        }
        q = clip(q, SUGGEST_QUERY_MAX_CHARS);
        try {
            JSONObject body = new JSONObject();
            body.put("context", contextJson());
            body.put("input", q);
            String raw = postJson("youtube-suggest",
                    MUSIC_ORIGIN + "/youtubei/v1/music/get_search_suggestions?prettyPrint=false",
                    body.toString(), webRemixHeaders());
            JSONObject root = new JSONObject(raw);
            updateVisitorData(root);

            JSONArray suggestions = new JSONArray();
            Set<String> seen = new HashSet<String>();
            JSONArray sections = root.optJSONArray("contents");
            if (sections != null) {
                for (int i = 0; i < sections.length() && suggestions.length() < SUGGESTION_LIMIT; i++) {
                    JSONObject section = sections.optJSONObject(i);
                    JSONObject sectionRenderer = section != null
                            ? section.optJSONObject("searchSuggestionsSectionRenderer") : null;
                    JSONArray items = sectionRenderer != null
                            ? sectionRenderer.optJSONArray("contents") : null;
                    if (items == null) continue;
                    for (int j = 0; j < items.length() && suggestions.length() < SUGGESTION_LIMIT; j++) {
                        JSONObject item = items.optJSONObject(j);
                        JSONObject renderer = item != null
                                ? item.optJSONObject("searchSuggestionRenderer") : null;
                        JSONObject suggestion = renderer != null
                                ? renderer.optJSONObject("suggestion") : null;
                        String text = textOf(suggestion);
                        if (!text.isEmpty() && seen.add(text)) suggestions.put(text);
                    }
                }
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("q", q);
            out.put("suggestions", suggestions);
            return HttpServer.ApiResponse.ok(out.toString());
        } catch (Exception e) {
            Log.w(TAG, "suggest failed: " + q, e);
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(
                    "YouTube suggest failed: " + describe(e)));
        }
    }

    public HttpServer.ApiResponse favoritesResponse() {
        try {
            synchronized (favoritesLock) {
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("favorites", favoritesJson(loadFavoritesLocked()));
                return HttpServer.ApiResponse.ok(out.toString());
            }
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(describe(e)));
        }
    }

    public HttpServer.ApiResponse favoritesToggleResponse(Map<String, String> query) {
        String type;
        String id;
        try {
            type = ApiValidator.require(query, "type").trim().toLowerCase(Locale.US);
            id = ApiValidator.require(query, "id").trim();
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(e.getMessage()));
        }
        if (!isFavoriteType(type)) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse("invalid type"));
        }
        if ("song".equals(type)) {
            if (!isVideoId(id)) return HttpServer.ApiResponse.ok(JsonUtil.okFalse("invalid id"));
        } else if (!isBrowseId(id)) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse("invalid id"));
        }

        // favorite=true|false：明確指定目標狀態（冪等，重試／雙擊／多部裝置同時按都安全）；
        // 沒有傳就維持舊行為：有就刪、沒有就加。
        String favoriteRaw = trimToEmpty(ApiValidator.optionalNullable(query, "favorite"));
        Boolean desired = null;
        if ("true".equalsIgnoreCase(favoriteRaw)) desired = Boolean.TRUE;
        else if ("false".equalsIgnoreCase(favoriteRaw)) desired = Boolean.FALSE;
        else if (!favoriteRaw.isEmpty()) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse("invalid favorite (use true or false)"));
        }

        String title = clip(ApiValidator.optionalNullable(query, "title"), FAV_TITLE_MAX);
        String artist = clip(ApiValidator.optionalNullable(query, "artist"), FAV_NAME_MAX);
        String album = clip(ApiValidator.optionalNullable(query, "album"), FAV_NAME_MAX);
        String subtitle = clip(ApiValidator.optionalNullable(query, "subtitle"), FAV_SUBTITLE_MAX);
        String thumbnail = sanitizeThumbnail(ApiValidator.optionalNullable(query, "thumbnail"));
        String duration = clip(ApiValidator.optionalNullable(query, "duration"), FAV_DURATION_MAX);
        int durationSeconds = 0;
        String durationRaw = ApiValidator.optionalNullable(query, "durationSeconds");
        if (durationRaw != null) {
            try {
                durationSeconds = Math.max(0, Math.min(86_400, Integer.parseInt(durationRaw.trim())));
            } catch (NumberFormatException ignored) {
            }
        }

        try {
            synchronized (favoritesLock) {
                List<JSONObject> list = loadFavoritesLocked();
                JSONObject existing = null;
                for (JSONObject f : list) {
                    if (type.equals(f.optString("type")) && id.equals(f.optString("id"))) {
                        existing = f;
                        break;
                    }
                }
                boolean favorite;
                boolean changed;
                if (existing != null) {
                    if (desired == null || !desired.booleanValue()) {
                        list.remove(existing);
                        favorite = false;
                        changed = true;
                    } else {
                        favorite = true; // 已經是最愛：冪等，不改
                        changed = false;
                    }
                } else if (desired != null && !desired.booleanValue()) {
                    favorite = false; // 本來就不是最愛：冪等，不改
                    changed = false;
                } else {
                    JSONObject o = new JSONObject();
                    o.put("type", type);
                    o.put("id", id);
                    if ("song".equals(type)) o.put("videoId", id);
                    else o.put("browseId", id);
                    o.put("title", title.isEmpty() ? id : title);
                    if (!artist.isEmpty()) o.put("artist", artist);
                    if (!album.isEmpty()) o.put("album", album);
                    if (!subtitle.isEmpty()) o.put("subtitle", subtitle);
                    if (!thumbnail.isEmpty()) o.put("thumbnail", thumbnail);
                    if (!duration.isEmpty()) o.put("duration", duration);
                    if (durationSeconds > 0) o.put("durationSeconds", durationSeconds);
                    o.put("addedAt", System.currentTimeMillis());
                    list.add(0, o);
                    while (list.size() > FAVORITES_MAX) list.remove(list.size() - 1);
                    favorite = true;
                    changed = true;
                }
                if (changed && !saveFavoritesLocked(list)) {
                    return HttpServer.ApiResponse.ok(JsonUtil.okFalse("could not save favorites"));
                }

                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("favorite", favorite);
                out.put("favorites", favoritesJson(list));
                return HttpServer.ApiResponse.ok(out.toString());
            }
        } catch (Exception e) {
            Log.w(TAG, "favorite toggle failed: " + type + ":" + id, e);
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(
                    "YouTube favorite failed: " + describe(e)));
        }
    }

    public HttpServer.ApiResponse lyricsResponse(Map<String, String> query) {
        String videoId = trimToEmpty(ApiValidator.optionalNullable(query, "videoId"));
        String title = clip(ApiValidator.optionalNullable(query, "title"), FAV_TITLE_MAX);
        String artist = clip(ApiValidator.optionalNullable(query, "artist"), FAV_NAME_MAX);
        String album = clip(ApiValidator.optionalNullable(query, "album"), FAV_NAME_MAX);
        String q = clip(trimToEmpty(ApiValidator.optionalNullable(query, "q")), QUERY_MAX_CHARS);
        int duration = 0;
        String durationRaw = ApiValidator.optionalNullable(query, "duration");
        if (durationRaw != null) {
            try {
                duration = Math.max(0, Math.min(86_400, Integer.parseInt(durationRaw.trim())));
            } catch (NumberFormatException ignored) {
            }
        }
        if (title.isEmpty() && videoId.isEmpty() && q.isEmpty()) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse("title or videoId is required"));
        }
        String cacheKey = !videoId.isEmpty() ? videoId
                : (!title.isEmpty() ? (title + "|" + artist)
                        : ("q|" + q.toLowerCase(Locale.US) + "|" + duration));
        synchronized (lyricsCache) {
            String cached = lyricsCache.get(cacheKey);
            if (cached != null) return HttpServer.ApiResponse.ok(cached);
            Long missAt = lyricsMiss.get(cacheKey);
            if (missAt != null) {
                if (System.currentTimeMillis() - missAt.longValue() < LYRICS_MISS_TTL_MS) {
                    return HttpServer.ApiResponse.ok(JsonUtil.okFalse("lyrics not found"));
                }
                lyricsMiss.remove(cacheKey);
            }
        }
        try {
            JSONObject result = title.isEmpty()
                    ? searchLyricsByQuery(q, duration)
                    : fetchLyrics(title, artist, album, duration);
            if (result == null) {
                // 只快取「確實找不到」；網絡錯誤（下面 catch）不快取，下次仍可重試。
                synchronized (lyricsCache) {
                    lyricsMiss.put(cacheKey, Long.valueOf(System.currentTimeMillis()));
                }
                return HttpServer.ApiResponse.ok(JsonUtil.okFalse("lyrics not found"));
            }
            String json = result.toString();
            synchronized (lyricsCache) {
                lyricsCache.put(cacheKey, json);
                lyricsMiss.remove(cacheKey);
            }
            return HttpServer.ApiResponse.ok(json);
        } catch (Exception e) {
            Log.w(TAG, "lyrics failed: " + (!q.isEmpty() ? q : title + " / " + artist), e);
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(
                    "lyrics failed: " + describe(e)));
        }
    }

    // ---------------------------------------------------------------------
    // MCP tools（XiaozhiBridge callTool switch 轉調）
    // ---------------------------------------------------------------------
    // 邏輯全部走上面同一批 *Response()，不另起實現：校驗、superseded、已下載優先
    // 播本機檔等行為與面板 HTTP 一致。結果轉成 LLM 易讀的精簡 JSON（去掉 thumbnail
    // 等長 URL，省 token）。*Response 本身不 throw，失敗回 ok:false＋error，
    // 這裡原樣轉成 isError。

    private static final int MCP_SEARCH_SONGS_MAX = 8;
    private static final int MCP_COLLECTIONS_MAX = 5;
    private static final int MCP_BROWSE_SONGS_MAX = 25;
    private static final int MCP_FAVORITES_LIST_MAX = 50;

    /** nullable／缺席欄位統一當空字串（org.json 對 JSON null optString 會回 "null"）。 */
    private static String mcpStr(JSONObject o, String key) {
        if (o == null || o.isNull(key)) return "";
        return o.optString(key, "").trim();
    }

    private static JSONArray mcpSongs(JSONArray src, int max) throws JSONException {
        JSONArray out = new JSONArray();
        if (src == null) return out;
        for (int i = 0; i < src.length() && out.length() < max; i++) {
            JSONObject s = src.optJSONObject(i);
            if (s == null) continue;
            JSONObject o = new JSONObject();
            o.put("videoId", mcpStr(s, "videoId"));
            o.put("title", mcpStr(s, "title"));
            String artist = mcpStr(s, "artist");
            if (!artist.isEmpty()) o.put("artist", artist);
            String duration = mcpStr(s, "duration");
            if (!duration.isEmpty()) o.put("duration", duration);
            out.put(o);
        }
        return out;
    }

    private static JSONArray mcpCollections(JSONArray src, int max) throws JSONException {
        JSONArray out = new JSONArray();
        if (src == null) return out;
        for (int i = 0; i < src.length() && out.length() < max; i++) {
            JSONObject c = src.optJSONObject(i);
            if (c == null) continue;
            JSONObject o = new JSONObject();
            o.put("browseId", mcpStr(c, "browseId"));
            o.put("title", mcpStr(c, "title"));
            String subtitle = mcpStr(c, "subtitle");
            if (!subtitle.isEmpty()) o.put("subtitle", subtitle);
            out.put(o);
        }
        return out;
    }

    private JSONObject mcpSearchBody(String q) throws JSONException {
        Map<String, String> query = new HashMap<String, String>();
        query.put("q", q);
        return new JSONObject(searchResponse(query).body);
    }

    /** self.media.search_youtube_music 本體。 */
    public SonarCenter.McpResult mcpSearch(JSONObject arguments) {
        String q = arguments.optString("q", "").trim();
        if (q.isEmpty()) return SonarCenter.McpResult.missingArg("q");
        try {
            JSONObject res = mcpSearchBody(q);
            if (!res.optBoolean("ok", false)) {
                return SonarCenter.McpResult.err(mcpStr(res, "error").isEmpty()
                        ? "YouTube search failed" : mcpStr(res, "error"));
            }
            JSONArray songs = mcpSongs(res.optJSONArray("songs"), MCP_SEARCH_SONGS_MAX);
            JSONArray albums = mcpCollections(res.optJSONArray("albums"), MCP_COLLECTIONS_MAX);
            JSONArray playlists = mcpCollections(res.optJSONArray("playlists"), MCP_COLLECTIONS_MAX);
            JSONArray artists = mcpCollections(res.optJSONArray("artists"), MCP_COLLECTIONS_MAX);
            if (songs.length() == 0 && albums.length() == 0 && playlists.length() == 0
                    && artists.length() == 0) {
                return SonarCenter.McpResult.ok("no YouTube Music results for \"" + q + "\"");
            }
            JSONObject out = new JSONObject();
            if (songs.length() > 0) out.put("songs", songs);
            if (albums.length() > 0) out.put("albums", albums);
            if (playlists.length() > 0) out.put("playlists", playlists);
            if (artists.length() > 0) out.put("artists", artists);
            return SonarCenter.McpResult.ok(out.toString());
        } catch (JSONException e) {
            return SonarCenter.McpResult.err("YouTube search failed: " + describe(e));
        }
    }

    /** self.media.browse_youtube_music 本體。 */
    public SonarCenter.McpResult mcpBrowse(JSONObject arguments) {
        String browseId = arguments.optString("browseId", "").trim();
        if (browseId.isEmpty()) return SonarCenter.McpResult.missingArg("browseId");
        try {
            Map<String, String> query = new HashMap<String, String>();
            query.put("browseId", browseId);
            JSONObject res = new JSONObject(browseResponse(query).body);
            if (!res.optBoolean("ok", false)) {
                return SonarCenter.McpResult.err(mcpStr(res, "error").isEmpty()
                        ? "YouTube browse failed" : mcpStr(res, "error"));
            }
            JSONObject out = new JSONObject();
            out.put("kind", mcpStr(res, "kind"));
            out.put("title", mcpStr(res, "title"));
            String subtitle = mcpStr(res, "subtitle");
            if (!subtitle.isEmpty()) out.put("subtitle", subtitle);
            JSONArray allSongs = res.optJSONArray("songs");
            int total = allSongs == null ? 0 : allSongs.length();
            out.put("songs", mcpSongs(allSongs, MCP_BROWSE_SONGS_MAX));
            if (total > MCP_BROWSE_SONGS_MAX) out.put("moreSongs", total - MCP_BROWSE_SONGS_MAX);
            JSONArray albums = mcpCollections(res.optJSONArray("albums"), MCP_COLLECTIONS_MAX);
            if (albums.length() > 0) out.put("albums", albums);
            JSONArray playlists = mcpCollections(res.optJSONArray("playlists"), MCP_COLLECTIONS_MAX);
            if (playlists.length() > 0) out.put("playlists", playlists);
            return SonarCenter.McpResult.ok(out.toString());
        } catch (JSONException e) {
            return SonarCenter.McpResult.err("YouTube browse failed: " + describe(e));
        }
    }

    /** self.media.play_youtube_music 本體：videoId 優先，否則 query 搜尋後播第一首歌。 */
    public SonarCenter.McpResult mcpPlay(JSONObject arguments) {
        String videoId = arguments.optString("videoId", "").trim();
        String title = arguments.optString("title", "").trim();
        String q = arguments.optString("query", "").trim();
        String label = title;
        try {
            if (videoId.isEmpty()) {
                if (q.isEmpty()) {
                    return SonarCenter.McpResult.err("provide either videoId or query");
                }
                JSONObject found = mcpSearchBody(q);
                if (!found.optBoolean("ok", false)) {
                    return SonarCenter.McpResult.err(mcpStr(found, "error").isEmpty()
                            ? "YouTube search failed" : mcpStr(found, "error"));
                }
                JSONArray songs = found.optJSONArray("songs");
                JSONObject top = songs == null ? null : songs.optJSONObject(0);
                if (top == null || mcpStr(top, "videoId").isEmpty()) {
                    return SonarCenter.McpResult.err("no song found on YouTube Music matching \""
                            + q + "\" - try different words or call self.media.search_youtube_music");
                }
                videoId = mcpStr(top, "videoId");
                title = mcpStr(top, "title");
                String artist = mcpStr(top, "artist");
                label = artist.isEmpty() ? title : title + " - " + artist;
            }
            Map<String, String> playQuery = new HashMap<String, String>();
            playQuery.put("videoId", videoId);
            if (!title.isEmpty()) playQuery.put("title", title);
            JSONObject res = new JSONObject(playResponse(playQuery).body);
            // 被更新的 play／stop 取代：HTTP 側明言「不是錯誤」，MCP 同樣不報 isError。
            if (res.optBoolean("superseded", false)) {
                return SonarCenter.McpResult.ok("superseded by a newer play/stop request");
            }
            if (!res.optBoolean("ok", false)) {
                return SonarCenter.McpResult.err(mcpStr(res, "error").isEmpty()
                        ? "YouTube playback failed" : mcpStr(res, "error"));
            }
            if (label.isEmpty()) {
                label = mcpStr(res, "playing").isEmpty() ? videoId : mcpStr(res, "playing");
            }
            return SonarCenter.McpResult.ok("now playing \"" + label + "\" (videoId=" + videoId + ")");
        } catch (JSONException e) {
            return SonarCenter.McpResult.err("YouTube playback failed: " + describe(e));
        }
    }

    /** self.media.stop_youtube_music 本體（連仍在 resolve 的 play 一起作廢）。 */
    public SonarCenter.McpResult mcpStop() {
        stopResponse();
        return SonarCenter.McpResult.ok("ok");
    }

    /** self.media.get_youtube_status 本體（共用播放器狀態，毫秒換成秒）。 */
    public SonarCenter.McpResult mcpStatus() {
        try {
            JSONObject res = new JSONObject(audioCenter.localMusicStatus().body);
            JSONObject out = new JSONObject();
            if (!res.optBoolean("hasTrack", false)) {
                out.put("hasTrack", false);
                String lastError = mcpStr(res, "lastError");
                if (!lastError.isEmpty()) out.put("lastError", lastError);
                return SonarCenter.McpResult.ok(out.toString());
            }
            out.put("hasTrack", true);
            out.put("playing", res.optBoolean("playing", false));
            out.put("name", mcpStr(res, "name"));
            String source = mcpStr(res, "source");
            if (!source.isEmpty()) out.put("source", source);
            String videoId = mcpStr(res, "videoId");
            if (!videoId.isEmpty()) out.put("videoId", videoId);
            out.put("positionSec", res.optInt("positionMs", 0) / 1000);
            int durationSec = res.optInt("durationMs", 0) / 1000;
            if (durationSec > 0) out.put("durationSec", durationSec);
            return SonarCenter.McpResult.ok(out.toString());
        } catch (JSONException e) {
            return SonarCenter.McpResult.err("status failed: " + describe(e));
        }
    }

    /** self.media.get_lyrics 本體：直接查 lrclib.net（唔經 YouTube）。無參數讀目前播放中嘅歌；或者用 query 自由搜尋，或用 title／artist／album／duration 精確搵。 */
    public SonarCenter.McpResult mcpLyrics(JSONObject arguments) {
        String videoId = mcpStr(arguments, "videoId");
        String title = mcpStr(arguments, "title");
        String artist = mcpStr(arguments, "artist");
        String album = mcpStr(arguments, "album");
        String query = mcpStr(arguments, "query");
        int duration = 0;
        String durationText = mcpStr(arguments, "duration");
        if (!durationText.isEmpty()) {
            try {
                duration = Math.max(0, Math.min(86_400, Integer.parseInt(durationText)));
            } catch (NumberFormatException ignored) {
            }
        }
        try {
            if (videoId.isEmpty() && title.isEmpty() && query.isEmpty()) {
                // 無參數：用共用播放器狀態拿目前播放中嘅歌（同 get_youtube_status 同一份資料，唔上網）。
                JSONObject status = new JSONObject(audioCenter.localMusicStatus().body);
                if (status.optBoolean("hasTrack", false)) {
                    String name = mcpStr(status, "name");
                    if (!name.isEmpty()) {
                        title = name;
                        String curVideoId = mcpStr(status, "videoId");
                        if (!curVideoId.isEmpty()) videoId = curVideoId;
                        if (duration <= 0) duration = status.optInt("durationMs", 0) / 1000;
                    }
                }
                if (videoId.isEmpty() && title.isEmpty()) {
                    return SonarCenter.McpResult.err(
                            "no song is playing - pass query, title or artist, or play a song first");
                }
            }
            if (title.isEmpty() && query.isEmpty()) {
                // 只有 videoId：如果正正就係目前播放中嘅歌，可以由播放狀態拿返歌名同歌長。
                JSONObject status = new JSONObject(audioCenter.localMusicStatus().body);
                if (status.optBoolean("hasTrack", false)
                        && videoId.equals(mcpStr(status, "videoId"))) {
                    title = mcpStr(status, "name");
                    if (duration <= 0) duration = status.optInt("durationMs", 0) / 1000;
                }
                if (title.isEmpty()) {
                    return SonarCenter.McpResult.err(
                            "title is required when videoId alone is not the currently playing song (or pass query)");
                }
            }
            Map<String, String> params = new HashMap<String, String>();
            if (title.isEmpty()) {
                // 自由文字：直接打 lrclib /api/search?q=...（唔經 YouTube 搜尋）
                params.put("q", query);
            } else {
                if (!videoId.isEmpty()) params.put("videoId", videoId);
                params.put("title", title);
                if (!artist.isEmpty()) params.put("artist", artist);
                if (!album.isEmpty()) params.put("album", album);
            }
            if (duration > 0) params.put("duration", String.valueOf(duration));
            JSONObject res = new JSONObject(lyricsResponse(params).body);
            if (!res.optBoolean("ok", false)) {
                String err = mcpStr(res, "error");
                return SonarCenter.McpResult.err(err.isEmpty() ? "lyrics not found" : err);
            }
            JSONObject out = new JSONObject();
            String outTitle = mcpStr(res, "title");
            out.put("title", outTitle.isEmpty() ? (title.isEmpty() ? query : title) : outTitle);
            String outArtist = mcpStr(res, "artist");
            if (outArtist.isEmpty()) outArtist = artist;
            if (!outArtist.isEmpty()) out.put("artist", outArtist);
            String outAlbum = mcpStr(res, "album");
            if (outAlbum.isEmpty()) outAlbum = album;
            if (!outAlbum.isEmpty()) out.put("album", outAlbum);
            int outDuration = res.optInt("duration", 0);
            if (outDuration <= 0) outDuration = duration;
            if (outDuration > 0) out.put("duration", outDuration);
            if (res.optBoolean("instrumental", false)) out.put("instrumental", true);
            String plain = mcpStr(res, "plainLyrics");
            String synced = mcpStr(res, "syncedLyrics");
            // lrclib 有時只有同步歌詞：剝走時間標籤，令 LLM 一定有乾淨文字可以照讀。
            if (plain.isEmpty() && !synced.isEmpty()) plain = lrcToPlain(synced);
            if (!plain.isEmpty()) out.put("plainLyrics", plain);
            if (!synced.isEmpty()) out.put("syncedLyrics", synced);
            String source = mcpStr(res, "source");
            if (!source.isEmpty()) out.put("source", source);
            return SonarCenter.McpResult.ok(out.toString());
        } catch (JSONException e) {
            return SonarCenter.McpResult.err("lyrics lookup failed: " + describe(e));
        }
    }

    /** self.media.list_youtube_favorites 本體。 */
    public SonarCenter.McpResult mcpFavorites() {
        try {
            JSONObject res = new JSONObject(favoritesResponse().body);
            if (!res.optBoolean("ok", false)) {
                return SonarCenter.McpResult.err(mcpStr(res, "error").isEmpty()
                        ? "could not read favorites" : mcpStr(res, "error"));
            }
            JSONArray src = res.optJSONArray("favorites");
            if (src == null || src.length() == 0) {
                return SonarCenter.McpResult.ok("no YouTube Music favorites yet");
            }
            JSONArray items = new JSONArray();
            for (int i = 0; i < src.length() && items.length() < MCP_FAVORITES_LIST_MAX; i++) {
                JSONObject f = src.optJSONObject(i);
                if (f == null) continue;
                JSONObject o = new JSONObject();
                o.put("type", mcpStr(f, "type"));
                o.put("id", mcpStr(f, "id"));
                o.put("title", mcpStr(f, "title"));
                String artist = mcpStr(f, "artist");
                if (!artist.isEmpty()) o.put("artist", artist);
                items.put(o);
            }
            JSONObject out = new JSONObject();
            out.put("favorites", items);
            if (src.length() > items.length()) out.put("more", src.length() - items.length());
            return SonarCenter.McpResult.ok(out.toString());
        } catch (JSONException e) {
            return SonarCenter.McpResult.err("could not read favorites: " + describe(e));
        }
    }

    /** self.media.set_youtube_favorite 本體：favorite 缺席補 "true"（冪等加入，LLM 重試安全）。 */
    public SonarCenter.McpResult mcpSetFavorite(JSONObject arguments) {
        String type = arguments.optString("type", "").trim();
        String id = arguments.optString("id", "").trim();
        if (type.isEmpty()) return SonarCenter.McpResult.missingArg("type");
        if (id.isEmpty()) return SonarCenter.McpResult.missingArg("id");
        String title = arguments.optString("title", "").trim();
        String artist = arguments.optString("artist", "").trim();
        String favorite = arguments.optString("favorite", "").trim();
        if (favorite.isEmpty()) favorite = "true";
        try {
            Map<String, String> query = new HashMap<String, String>();
            query.put("type", type);
            query.put("id", id);
            query.put("favorite", favorite);
            if (!title.isEmpty()) query.put("title", title);
            if (!artist.isEmpty()) query.put("artist", artist);
            JSONObject res = new JSONObject(favoritesToggleResponse(query).body);
            if (!res.optBoolean("ok", false)) {
                return SonarCenter.McpResult.err(mcpStr(res, "error").isEmpty()
                        ? "YouTube favorite failed" : mcpStr(res, "error"));
            }
            String name = title.isEmpty() ? id : title;
            return SonarCenter.McpResult.ok(res.optBoolean("favorite", false)
                    ? "\"" + name + "\" is in the YouTube Music favorites"
                    : "\"" + name + "\" is not in the YouTube Music favorites");
        } catch (JSONException e) {
            return SonarCenter.McpResult.err("YouTube favorite failed: " + describe(e));
        }
    }

    public void shutdown() {
        proxy.shutdown();
        try {
            downloadExecutor.shutdownNow();
        } catch (Throwable ignored) {
        }
        synchronized (downloadLock) {
            for (DownloadJob job : downloadJobs.values()) {
                job.cancelRequested = true;
            }
            downloadJobs.clear();
        }
    }

    // ---------------------------------------------------------------------
    // 搜尋／瀏覽
    // ---------------------------------------------------------------------

    public SearchResults search(String query) throws IOException, JSONException {
        String raw = searchRaw(query);
        return parseSearchResponse(raw);
    }

    public BrowseResult browse(String browseId) throws IOException, JSONException {
        String raw = browseRaw(browseId);
        BrowseResult result = parseBrowseResponse(raw, browseId);
        // 長播放清單：首批只有約 100 首，要跟 continuation 取齊（有頁數上限）。
        String token = result.continuation;
        int pages = 0;
        while (token != null && !token.isEmpty() && pages < BROWSE_CONTINUATION_MAX_PAGES) {
            pages++;
            token = parseBrowseContinuation(browseContinuationRaw(token), result);
        }
        result.truncated = token != null && !token.isEmpty();
        result.continuation = null;
        return result;
    }

    private String browseContinuationRaw(String token) throws IOException, JSONException {
        JSONObject body = new JSONObject();
        body.put("context", contextJson());
        String enc;
        try {
            enc = java.net.URLEncoder.encode(token, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IOException(describe(e));
        }
        return postJson("youtube-browse-continuation",
                MUSIC_ORIGIN + "/youtubei/v1/browse?ctoken=" + enc + "&continuation=" + enc
                        + "&type=next&prettyPrint=false",
                body.toString(), webRemixHeaders());
    }

    private String searchRaw(String query) throws IOException, JSONException {
        JSONObject body = new JSONObject();
        body.put("context", contextJson());
        body.put("query", query == null ? "" : query);
        return postJson("youtube-search",
                MUSIC_ORIGIN + "/youtubei/v1/search?prettyPrint=false",
                body.toString(), webRemixHeaders());
    }

    private String browseRaw(String browseId) throws IOException, JSONException {
        JSONObject body = new JSONObject();
        body.put("context", contextJson());
        body.put("browseId", browseId);
        return postJson("youtube-browse",
                MUSIC_ORIGIN + "/youtubei/v1/browse?prettyPrint=false",
                body.toString(), webRemixHeaders());
    }

    private JSONObject contextJson() throws JSONException {
        JSONObject client = new JSONObject();
        client.put("clientName", "WEB_REMIX");
        client.put("clientVersion", webRemixVersion);
        client.put("hl", effectiveHl());
        putRegion(client);
        return new JSONObject().put("client", client);
    }

    private Map<String, String> webRemixHeaders() {
        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("Content-Type", "application/json; charset=UTF-8");
        headers.put("X-YouTube-Client-Name", "67");
        headers.put("X-YouTube-Client-Version", webRemixVersion);
        headers.put("Origin", MUSIC_ORIGIN);
        headers.put("Referer", MUSIC_ORIGIN + "/");
        headers.put("User-Agent", WEB_REMIX_UA);
        return headers;
    }

    private SearchResults parseSearchResponse(String raw) throws JSONException {
        JSONObject root = new JSONObject(raw);
        updateVisitorData(root);

        SearchResults out = new SearchResults();
        Set<String> songIds = new HashSet<String>();
        Set<String> collectionIds = new HashSet<String>();

        JSONObject sectionList = searchSectionList(root);
        if (sectionList != null) {
            JSONArray sections = sectionList.optJSONArray("contents");
            if (sections != null) {
                for (int i = 0; i < sections.length(); i++) {
                    JSONObject section = sections.optJSONObject(i);
                    if (section == null) continue;

                    JSONObject card = section.optJSONObject("musicCardShelfRenderer");
                    if (card != null) {
                        parseSearchCard(card, out, songIds, collectionIds);
                        continue;
                    }
                    JSONObject itemSection = section.optJSONObject("itemSectionRenderer");
                    if (itemSection != null) {
                        parseSearchItems(itemSection.optJSONArray("contents"), out, songIds,
                                collectionIds);
                        continue;
                    }
                    JSONObject shelf = section.optJSONObject("musicShelfRenderer");
                    if (shelf != null) {
                        parseSearchItems(shelf.optJSONArray("contents"), out, songIds,
                                collectionIds);
                        continue;
                    }
                    JSONObject carousel = section.optJSONObject("musicCarouselShelfRenderer");
                    if (carousel != null) {
                        parseSearchItems(carousel.optJSONArray("contents"), out, songIds,
                                collectionIds);
                    }
                }
            }
        }

        if (out.songs.isEmpty() && out.albums.isEmpty() && out.playlists.isEmpty()
                && out.artists.isEmpty()) {
            walkSearchTree(root, out, songIds, collectionIds);
        }
        return out;
    }

    private BrowseResult parseBrowseResponse(String raw, String browseId) throws JSONException {
        JSONObject root = new JSONObject(raw);
        updateVisitorData(root);

        BrowseResult out = new BrowseResult();
        out.browseId = browseId;
        out.kind = collectionKind(browseId);
        if (out.kind == null) out.kind = "unknown";

        JSONObject micro = root.optJSONObject("microformat");
        JSONObject microData = micro != null
                ? micro.optJSONObject("microformatDataRenderer") : null;
        if (microData != null) {
            out.title = microData.optString("title", "");
            out.subtitle = stripTypeLabelFromText(microData.optString("description", ""));
            out.thumbnailUrl = thumbnailUrlFromMicro(microData);
        }
        if (out.title == null || out.title.isEmpty()) out.title = browseId;

        if ("album".equals(out.kind)) {
            // 專輯頁的歌多數沒有獨立歌手欄：歌手要由頁面 header 取，不可以用 microformat.description
            // （它是一段介紹文字，之前被當成每首歌的 artist，連累下載檔名、歌詞查詢與最愛）。
            String[] header = albumHeaderInfo(root);
            String albumArtist = header[0];
            if (!header[1].isEmpty()) out.subtitle = header[1];
            else out.subtitle = clip(out.subtitle, 80);
            if (header[2] != null && !header[2].isEmpty()
                    && (microData == null || microData.optString("title", "").isEmpty())) {
                out.title = header[2];
            }
            JSONObject shelf = browseSecondaryShelf(root, "musicShelfRenderer");
            if (shelf == null) shelf = findFirstObject(root, "musicShelfRenderer");
            parseTrackContents(shelf != null ? shelf.optJSONArray("contents") : null,
                    out.songs, false, albumArtist, out.title, out.seenSongIds);
        } else if ("playlist".equals(out.kind)) {
            JSONObject shelf = browseSecondaryShelf(root, "musicPlaylistShelfRenderer");
            if (shelf == null) shelf = findFirstObject(root, "musicPlaylistShelfRenderer");
            parseTrackContents(shelf != null ? shelf.optJSONArray("contents") : null,
                    out.songs, false, "", "", out.seenSongIds);
            out.continuation = continuationTokenOfShelf(shelf);
        } else if ("artist".equals(out.kind)) {
            parseArtist(root, out);
        } else {
            JSONObject shelf = findFirstObject(root, "musicShelfRenderer");
            parseTrackContents(shelf != null ? shelf.optJSONArray("contents") : null,
                    out.songs, false, out.subtitle, out.title, null);
        }
        return out;
    }

    private static JSONObject searchSectionList(JSONObject root) {
        JSONObject contents = root.optJSONObject("contents");
        if (contents != null) {
            JSONObject tabbed = contents.optJSONObject("tabbedSearchResultsRenderer");
            if (tabbed != null) {
                JSONArray tabs = tabbed.optJSONArray("tabs");
                JSONObject tab = tabs != null ? tabs.optJSONObject(0) : null;
                JSONObject tabRenderer = tab != null ? tab.optJSONObject("tabRenderer") : null;
                JSONObject content = tabRenderer != null
                        ? tabRenderer.optJSONObject("content") : null;
                JSONObject sectionList = content != null
                        ? content.optJSONObject("sectionListRenderer") : null;
                if (sectionList != null) return sectionList;
            }
        }
        return findFirstObject(root, "sectionListRenderer");
    }

    /**
     * 專輯頁 header → {歌手, 乾淨副標題（歌手 • 年份）, 標題}。兩種 header 都支援：
     * 新版 musicResponsiveHeaderRenderer（straplineTextOne ＝歌手），
     * 舊版 musicDetailHeaderRenderer（subtitle runs：類型 • 歌手 • 年份，歌手 run 帶 UC… browseId）。
     * 找不到就回空字串（artist 空好過錯）。
     */
    static String[] albumHeaderInfo(JSONObject root) {
        String artist = "";
        String subtitle = "";
        String title = "";

        JSONObject responsive = findFirstObject(root, "musicResponsiveHeaderRenderer");
        if (responsive != null) {
            title = textOf(responsive.optJSONObject("title"));
            artist = textOf(responsive.optJSONObject("straplineTextOne"));
            List<String> parts = new ArrayList<String>();
            addMetaParts(parts, textOf(responsive.optJSONObject("subtitle")));
            stripKnownTypeLabel(parts);
            List<String> sub = new ArrayList<String>();
            if (!artist.isEmpty()) sub.add(artist);
            sub.addAll(parts);
            subtitle = join(sub, " • ");
        }
        if (artist.isEmpty()) {
            JSONObject detail = findFirstObject(root, "musicDetailHeaderRenderer");
            if (detail != null) {
                if (title.isEmpty()) title = textOf(detail.optJSONObject("title"));
                JSONObject sub = detail.optJSONObject("subtitle");
                JSONArray runs = sub != null ? sub.optJSONArray("runs") : null;
                if (runs != null) {
                    for (int i = 0; i < runs.length() && artist.isEmpty(); i++) {
                        JSONObject run = runs.optJSONObject(i);
                        if (run == null) continue;
                        JSONObject nav = run.optJSONObject("navigationEndpoint");
                        JSONObject browse = nav != null ? nav.optJSONObject("browseEndpoint") : null;
                        String id = browse != null ? browse.optString("browseId", "") : "";
                        if (id.startsWith("UC")) artist = run.optString("text", "").trim();
                    }
                }
                List<String> parts = new ArrayList<String>();
                addMetaParts(parts, textOf(sub));
                stripKnownTypeLabel(parts);
                subtitle = join(parts, " • ");
                if (artist.isEmpty()) {
                    // 沒有帶 browseId 的歌手 run：取第一個不是年份／曲數的部份
                    for (String part : parts) {
                        if (!looksLikeCountOrYear(part) && !isTypeLabel(part)) {
                            artist = part;
                            break;
                        }
                    }
                }
            }
        }
        return new String[] { artist, subtitle, title };
    }

    private static String continuationTokenOfContents(JSONArray contents) {
        if (contents == null) return "";
        for (int i = contents.length() - 1; i >= 0; i--) {
            JSONObject item = contents.optJSONObject(i);
            JSONObject cir = item != null ? item.optJSONObject("continuationItemRenderer") : null;
            if (cir == null) continue;
            JSONObject endpoint = cir.optJSONObject("continuationEndpoint");
            JSONObject command = endpoint != null ? endpoint.optJSONObject("continuationCommand") : null;
            String token = command != null ? command.optString("token", "") : "";
            if (!token.isEmpty()) return token;
        }
        return "";
    }

    /** 舊版 shelf.continuations[0].nextContinuationData.continuation。 */
    private static String continuationTokenOfLegacy(JSONObject shelf) {
        JSONArray continuations = shelf != null ? shelf.optJSONArray("continuations") : null;
        JSONObject first = continuations != null ? continuations.optJSONObject(0) : null;
        JSONObject next = first != null ? first.optJSONObject("nextContinuationData") : null;
        return next != null ? next.optString("continuation", "") : "";
    }

    private static String continuationTokenOfShelf(JSONObject shelf) {
        if (shelf == null) return "";
        String token = continuationTokenOfContents(shelf.optJSONArray("contents"));
        return token.isEmpty() ? continuationTokenOfLegacy(shelf) : token;
    }

    /**
     * 解析播放清單下一批，加入 out.songs；回傳再下一批的 token（沒有＝空字串）。
     * 新版：onResponseReceivedActions[].appendContinuationItemsAction.continuationItems；
     * 舊版：continuationContents.musicPlaylistShelfContinuation.contents。
     */
    static String parseBrowseContinuation(String raw, BrowseResult out) throws JSONException {
        JSONObject root = new JSONObject(raw);
        JSONArray items = null;
        String legacyToken = "";
        JSONArray actions = root.optJSONArray("onResponseReceivedActions");
        if (actions != null) {
            for (int i = 0; i < actions.length() && items == null; i++) {
                JSONObject action = actions.optJSONObject(i);
                JSONObject append = action != null
                        ? action.optJSONObject("appendContinuationItemsAction") : null;
                if (append != null) items = append.optJSONArray("continuationItems");
            }
        }
        if (items == null) {
            JSONObject cc = root.optJSONObject("continuationContents");
            JSONObject shelf = cc != null ? cc.optJSONObject("musicPlaylistShelfContinuation") : null;
            if (shelf != null) {
                items = shelf.optJSONArray("contents");
                legacyToken = continuationTokenOfLegacy(shelf);
            }
        }
        if (items == null) return "";
        parseTrackContents(items, out.songs, false, "", "", out.seenSongIds);
        String token = continuationTokenOfContents(items);
        return token.isEmpty() ? legacyToken : token;
    }

    private static JSONObject browseSecondaryShelf(JSONObject root, String shelfKey) {
        JSONObject contents = root.optJSONObject("contents");
        JSONObject two = contents != null
                ? contents.optJSONObject("twoColumnBrowseResultsRenderer") : null;
        JSONObject secondary = two != null ? two.optJSONObject("secondaryContents") : null;
        JSONObject sectionList = secondary != null
                ? secondary.optJSONObject("sectionListRenderer") : null;
        JSONArray sections = sectionList != null ? sectionList.optJSONArray("contents") : null;
        if (sections == null) return null;
        for (int i = 0; i < sections.length(); i++) {
            JSONObject section = sections.optJSONObject(i);
            JSONObject shelf = section != null ? section.optJSONObject(shelfKey) : null;
            if (shelf != null) return shelf;
        }
        return null;
    }

    private static void parseSearchCard(JSONObject card, SearchResults out, Set<String> songIds,
            Set<String> collectionIds) {
        String title = textOf(card.optJSONObject("title"));
        String subtitle = textOf(card.optJSONObject("subtitle"));
        String browseId = browseIdFromCard(card);
        String kind = collectionKindOf(card, browseId);
        if (kind != null && !kind.isEmpty() && !title.isEmpty()) {
            addCollection(out, new Collection(browseId, title, stripTypeLabelFromText(subtitle),
                    thumbnailUrl(card), kind), collectionIds);
        }

        JSONArray contents = card.optJSONArray("contents");
        if (contents == null) return;
        String artistHint = "artist".equals(kind) ? title : "";
        for (int i = 0; i < contents.length(); i++) {
            JSONObject item = contents.optJSONObject(i);
            JSONObject li = item != null
                    ? item.optJSONObject("musicResponsiveListItemRenderer") : null;
            if (li != null) {
                addSong(out, parseTrack(li, true, artistHint, ""), songIds);
            }
        }
    }

    private static void parseSearchItems(JSONArray items, SearchResults out, Set<String> songIds,
            Set<String> collectionIds) {
        if (items == null) return;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            JSONObject li = item.optJSONObject("musicResponsiveListItemRenderer");
            if (li != null) {
                parseSearchResponsiveItem(li, out, songIds, collectionIds);
                continue;
            }
            JSONObject tr = item.optJSONObject("musicTwoRowItemRenderer");
            if (tr != null) {
                parseSearchTwoRowItem(tr, out, collectionIds);
            }
        }
    }

    private static void parseSearchResponsiveItem(JSONObject li, SearchResults out,
            Set<String> songIds, Set<String> collectionIds) {
        // 先看 videoId：歌曲 row 的第二欄（歌手／專輯）本身都有 browseEndpoint，
        // 如果先看 browseId 就會將每首歌都誤判成歌手／專輯。有 videoId 就是歌。
        String videoId = videoIdOf(li);
        if (isVideoId(videoId) && !isEpisodeItem(li)) {
            addSong(out, parseTrack(li, true, "", ""), songIds);
            return;
        }
        String browseId = browseIdOf(li);
        String kind = collectionKindOf(li, browseId);
        if (kind != null && !kind.isEmpty()) {
            addCollection(out, collectionFromResponsive(li, kind, browseId, true), collectionIds);
        }
    }

    private static void parseSearchTwoRowItem(JSONObject tr, SearchResults out,
            Set<String> collectionIds) {
        String browseId = browseIdOf(tr);
        String kind = collectionKindOf(tr, browseId);
        if (kind != null && !kind.isEmpty()) {
            addCollection(out, collectionFromTwoRow(tr, kind, browseId), collectionIds);
        }
    }

    private static void walkSearchTree(Object node, SearchResults out, Set<String> songIds,
            Set<String> collectionIds) {
        if (node == null || node == JSONObject.NULL) return;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONObject li = obj.optJSONObject("musicResponsiveListItemRenderer");
            if (li != null) {
                parseSearchResponsiveItem(li, out, songIds, collectionIds);
                return;
            }
            JSONObject tr = obj.optJSONObject("musicTwoRowItemRenderer");
            if (tr != null) {
                parseSearchTwoRowItem(tr, out, collectionIds);
                return;
            }
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                walkSearchTree(obj.opt(keys.next()), out, songIds, collectionIds);
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                walkSearchTree(arr.opt(i), out, songIds, collectionIds);
            }
        }
    }

    private static void parseArtist(JSONObject root, BrowseResult out) {
        JSONObject contents = root.optJSONObject("contents");
        JSONObject single = contents != null
                ? contents.optJSONObject("singleColumnBrowseResultsRenderer") : null;
        JSONArray tabs = single != null ? single.optJSONArray("tabs") : null;
        JSONObject tab = tabs != null ? tabs.optJSONObject(0) : null;
        JSONObject tabRenderer = tab != null ? tab.optJSONObject("tabRenderer") : null;
        JSONObject content = tabRenderer != null ? tabRenderer.optJSONObject("content") : null;
        JSONObject sectionList = content != null
                ? content.optJSONObject("sectionListRenderer") : null;
        JSONArray sections = sectionList != null ? sectionList.optJSONArray("contents") : null;
        if (sections == null) return;

        Set<String> songIds = new HashSet<String>();
        Set<String> collectionIds = new HashSet<String>();
        for (int i = 0; i < sections.length(); i++) {
            JSONObject section = sections.optJSONObject(i);
            if (section == null) continue;
            JSONObject shelf = section.optJSONObject("musicShelfRenderer");
            if (shelf != null) {
                parseArtistItems(shelf.optJSONArray("contents"), out, songIds, collectionIds);
                continue;
            }
            JSONObject carousel = section.optJSONObject("musicCarouselShelfRenderer");
            if (carousel != null) {
                parseArtistItems(carousel.optJSONArray("contents"), out, songIds, collectionIds);
            }
        }
    }

    private static void parseArtistItems(JSONArray items, BrowseResult out, Set<String> songIds,
            Set<String> collectionIds) {
        if (items == null) return;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            JSONObject li = item.optJSONObject("musicResponsiveListItemRenderer");
            if (li != null) {
                String album = columnText(li, 3);
                addSong(out.songs, parseTrack(li, false, out.title, album), songIds);
                continue;
            }
            JSONObject tr = item.optJSONObject("musicTwoRowItemRenderer");
            if (tr != null) {
                String browseId = browseIdOf(tr);
                String kind = collectionKindOf(tr, browseId);
                if (kind != null && !kind.isEmpty()) {
                    addCollection(out, collectionFromTwoRow(tr, kind, browseId), collectionIds);
                }
            }
        }
    }

    private static void parseTrackContents(JSONArray contents, List<Song> songs,
            boolean searchStyle, String artistHint, String albumHint, Set<String> songIds) {
        if (contents == null) return;
        Set<String> seen = songIds != null ? songIds : new HashSet<String>();
        for (int i = 0; i < contents.length(); i++) {
            JSONObject item = contents.optJSONObject(i);
            JSONObject li = item != null
                    ? item.optJSONObject("musicResponsiveListItemRenderer") : null;
            if (li != null) {
                addSong(songs, parseTrack(li, searchStyle, artistHint, albumHint), seen);
            }
        }
    }

    private static Song parseTrack(JSONObject item, boolean searchStyle, String artistHint,
            String albumHint) {
        String title = columnText(item, 0);
        String videoId = videoIdOf(item);
        if (title.isEmpty() || !isVideoId(videoId)) return null;

        List<String> meta = metaParts(item, 1, searchStyle);
        String durationText = extractDuration(meta);
        String artist = firstNonCount(meta);
        if (artist.isEmpty()) artist = artistHint == null ? "" : artistHint;

        String album = albumHint == null ? "" : albumHint;
        if (album.isEmpty()) {
            boolean seenArtist = false;
            for (String part : meta) {
                if (looksLikeCountOrYear(part) || isTypeLabel(part)) continue;
                if (!seenArtist) {
                    seenArtist = true;
                    continue;
                }
                album = part;
                break;
            }
        }

        return new Song(videoId, title, artist, album, durationText, thumbnailUrl(item),
                parseDurationSeconds(durationText));
    }

    private static Collection collectionFromResponsive(JSONObject li, String kind, String browseId,
            boolean searchStyle) {
        String title = columnText(li, 0);
        if (title.isEmpty()) return null;
        List<String> meta = metaParts(li, 1, searchStyle);
        if (!searchStyle) stripKnownTypeLabel(meta);
        return new Collection(browseId, title, join(meta, " • "), thumbnailUrl(li), kind);
    }

    private static Collection collectionFromTwoRow(JSONObject tr, String kind, String browseId) {
        String title = textOf(tr.optJSONObject("title"));
        if (title.isEmpty()) return null;
        String subtitle = stripTypeLabelFromText(textOf(tr.optJSONObject("subtitle")));
        return new Collection(browseId, title, subtitle, thumbnailUrl(tr), kind);
    }

    private static void addSong(SearchResults out, Song song, Set<String> songIds) {
        addSong(out.songs, song, songIds);
    }

    private static void addSong(List<Song> songs, Song song, Set<String> songIds) {
        if (song == null || song.videoId == null || song.videoId.isEmpty()) return;
        if (songIds.add(song.videoId)) songs.add(song);
    }

    private static void addCollection(SearchResults out, Collection c, Set<String> ids) {
        if (c == null || c.browseId == null || c.browseId.isEmpty()) return;
        String key = c.kind + ":" + c.browseId;
        if (!ids.add(key)) return;
        if ("album".equals(c.kind)) out.albums.add(c);
        else if ("playlist".equals(c.kind)) out.playlists.add(c);
        else if ("artist".equals(c.kind)) out.artists.add(c);
    }

    private static void addCollection(BrowseResult out, Collection c, Set<String> ids) {
        if (c == null || c.browseId == null || c.browseId.isEmpty()) return;
        String key = c.kind + ":" + c.browseId;
        if (!ids.add(key)) return;
        if ("album".equals(c.kind)) out.albums.add(c);
        else if ("playlist".equals(c.kind)) out.playlists.add(c);
        else if ("artist".equals(c.kind)) out.artists.add(c);
    }

    // ---------------------------------------------------------------------
    // 搜尋／瀏覽的 JSON 解析輔助函式
    // ---------------------------------------------------------------------

    private static JSONObject findFirstObject(Object node, String key) {
        if (node == null || node == JSONObject.NULL) return null;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONObject direct = obj.optJSONObject(key);
            if (direct != null) return direct;
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                JSONObject found = findFirstObject(obj.opt(keys.next()), key);
                if (found != null) return found;
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject found = findFirstObject(arr.opt(i), key);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static String columnText(JSONObject item, int index) {
        JSONArray flex = item.optJSONArray("flexColumns");
        if (flex == null || index < 0 || index >= flex.length()) return "";
        JSONObject col = flex.optJSONObject(index);
        if (col == null) return "";
        JSONObject renderer = col.optJSONObject("musicResponsiveListItemFlexColumnRenderer");
        if (renderer == null) return "";
        return textOf(renderer.optJSONObject("text")).trim();
    }

    private static String fixedColumnText(JSONObject item) {
        JSONArray fixed = item.optJSONArray("fixedColumns");
        if (fixed == null || fixed.length() == 0) return "";
        JSONObject col = fixed.optJSONObject(0);
        if (col == null) return "";
        JSONObject renderer = col.optJSONObject("musicResponsiveListItemFixedColumnRenderer");
        if (renderer == null) return "";
        return textOf(renderer.optJSONObject("text")).trim();
    }

    private static String textOf(JSONObject text) {
        if (text == null) return "";
        String simple = text.optString("simpleText", "");
        if (!simple.isEmpty()) return simple;
        JSONArray runs = text.optJSONArray("runs");
        if (runs == null) return text.optString("text", "");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < runs.length(); i++) {
            JSONObject run = runs.optJSONObject(i);
            if (run != null) sb.append(run.optString("text", ""));
        }
        return sb.toString();
    }

    private static List<String> metaParts(JSONObject item, int fromColumn, boolean dropFirst) {
        List<String> parts = new ArrayList<String>();
        JSONArray flex = item.optJSONArray("flexColumns");
        if (flex != null) {
            for (int i = fromColumn; i < flex.length(); i++) {
                addMetaParts(parts, columnText(item, i));
            }
        }
        addMetaParts(parts, fixedColumnText(item));
        if (dropFirst && !parts.isEmpty()) parts.remove(0);
        return parts;
    }

    private static void addMetaParts(List<String> parts, String text) {
        if (text == null || text.isEmpty()) return;
        String[] raw = text.split("•");
        for (String part : raw) {
            String p = part.trim();
            if (!p.isEmpty()) parts.add(p);
        }
    }

    private static void stripKnownTypeLabel(List<String> parts) {
        if (!parts.isEmpty() && isTypeLabel(parts.get(0))) parts.remove(0);
    }

    private static String stripTypeLabelFromText(String text) {
        if (text == null || text.isEmpty()) return "";
        List<String> parts = new ArrayList<String>();
        addMetaParts(parts, text);
        stripKnownTypeLabel(parts);
        return join(parts, " • ");
    }

    private static boolean isTypeLabel(String value) {
        if (value == null) return false;
        String v = value.trim();
        if (v.isEmpty()) return false;
        return TYPE_LABELS.contains(v) || TYPE_LABELS.contains(v.toLowerCase(Locale.US));
    }

    private static String extractDuration(List<String> parts) {
        for (int i = parts.size() - 1; i >= 0; i--) {
            if (isDurationText(parts.get(i))) return parts.remove(i);
        }
        return "";
    }

    private static String firstNonCount(List<String> parts) {
        for (String part : parts) {
            if (looksLikeCountOrYear(part) || isTypeLabel(part)) continue;
            return part;
        }
        return "";
    }

    private static boolean looksLikeCountOrYear(String value) {
        if (value == null) return false;
        String s = value.trim();
        if (s.isEmpty()) return false;
        String lower = s.toLowerCase(Locale.US);
        if ((lower.contains("view") || lower.contains("play") || lower.contains("subscriber")
                || lower.contains("monthly")) && s.matches(".*\\d.*")) {
            return true;
        }
        if (s.startsWith("播放次數") || s.startsWith("觀看次數") || s.startsWith("播放")
                || s.startsWith("觀看") || s.startsWith("位每月觀眾")
                || s.startsWith("訂閱者") || s.startsWith("每月觀眾")) {
            return true;
        }
        if (s.contains("位每月觀眾") || s.contains("訂閱者")) return true;
        return s.matches("\\d{4}年?");
    }

    private static String thumbnailUrl(JSONObject item) {
        JSONObject thumb = item.optJSONObject("thumbnail");
        JSONObject musicThumb = thumb != null
                ? thumb.optJSONObject("musicThumbnailRenderer") : null;
        JSONObject inner = musicThumb != null ? musicThumb.optJSONObject("thumbnail") : null;
        return lastThumbnailUrl(inner);
    }

    private static String thumbnailUrlFromMicro(JSONObject microData) {
        return lastThumbnailUrl(microData != null ? microData.optJSONObject("thumbnail") : null);
    }

    private static String lastThumbnailUrl(JSONObject thumbnail) {
        if (thumbnail == null) return "";
        JSONArray thumbs = thumbnail.optJSONArray("thumbnails");
        if (thumbs == null || thumbs.length() == 0) return "";
        JSONObject last = thumbs.optJSONObject(thumbs.length() - 1);
        return last != null ? last.optString("url", "") : "";
    }

    private static String browseIdFromCard(JSONObject card) {
        JSONObject onTap = card.optJSONObject("onTap");
        String id = browseIdFromNavigation(onTap);
        if (!id.isEmpty()) return id;
        JSONObject title = card.optJSONObject("title");
        JSONArray runs = title != null ? title.optJSONArray("runs") : null;
        if (runs != null) {
            for (int i = 0; i < runs.length(); i++) {
                JSONObject run = runs.optJSONObject(i);
                id = run != null ? browseIdFromNavigation(run.optJSONObject("navigationEndpoint")) : "";
                if (!id.isEmpty()) return id;
            }
        }
        return "";
    }

    private static String browseIdOf(JSONObject item) {
        String id = browseIdFromNavigation(item.optJSONObject("navigationEndpoint"));
        if (!id.isEmpty()) return id;
        // musicTwoRowItemRenderer（搜尋 carousel／歌手頁專輯）通常將 browseId
        // 掛在 title.runs[].navigationEndpoint，而不是 renderer 本身。
        JSONObject title = item.optJSONObject("title");
        JSONArray titleRuns = title != null ? title.optJSONArray("runs") : null;
        if (titleRuns != null) {
            for (int i = 0; i < titleRuns.length(); i++) {
                JSONObject run = titleRuns.optJSONObject(i);
                id = run != null
                        ? browseIdFromNavigation(run.optJSONObject("navigationEndpoint")) : "";
                if (!id.isEmpty()) return id;
            }
        }
        JSONArray flex = item.optJSONArray("flexColumns");
        if (flex != null) {
            for (int i = 0; i < flex.length(); i++) {
                JSONObject col = flex.optJSONObject(i);
                JSONObject renderer = col != null
                        ? col.optJSONObject("musicResponsiveListItemFlexColumnRenderer") : null;
                JSONObject text = renderer != null ? renderer.optJSONObject("text") : null;
                JSONArray runs = text != null ? text.optJSONArray("runs") : null;
                if (runs == null) continue;
                for (int j = 0; j < runs.length(); j++) {
                    JSONObject run = runs.optJSONObject(j);
                    id = run != null
                            ? browseIdFromNavigation(run.optJSONObject("navigationEndpoint")) : "";
                    if (!id.isEmpty()) return id;
                }
            }
        }
        return "";
    }

    private static String browseIdFromNavigation(JSONObject navigation) {
        if (navigation == null) return "";
        JSONObject browse = navigation.optJSONObject("browseEndpoint");
        if (browse == null) return "";
        return browse.optString("browseId", "");
    }

    private static String videoIdOf(JSONObject item) {
        JSONObject playlist = item.optJSONObject("playlistItemData");
        if (playlist != null) {
            String v = playlist.optString("videoId", "");
            if (isVideoId(v)) return v;
        }
        String v = videoIdFromNavigation(item.optJSONObject("navigationEndpoint"));
        if (!v.isEmpty()) return v;

        JSONArray flex = item.optJSONArray("flexColumns");
        if (flex != null) {
            for (int i = 0; i < flex.length(); i++) {
                JSONObject col = flex.optJSONObject(i);
                JSONObject renderer = col != null
                        ? col.optJSONObject("musicResponsiveListItemFlexColumnRenderer") : null;
                JSONObject text = renderer != null ? renderer.optJSONObject("text") : null;
                JSONArray runs = text != null ? text.optJSONArray("runs") : null;
                if (runs == null) continue;
                for (int j = 0; j < runs.length(); j++) {
                    JSONObject run = runs.optJSONObject(j);
                    v = run != null
                            ? videoIdFromNavigation(run.optJSONObject("navigationEndpoint")) : "";
                    if (!v.isEmpty()) return v;
                }
            }
        }

        JSONObject overlay = item.optJSONObject("overlay");
        JSONObject overlayRenderer = overlay != null
                ? overlay.optJSONObject("musicItemThumbnailOverlayRenderer") : null;
        JSONObject content = overlayRenderer != null
                ? overlayRenderer.optJSONObject("content") : null;
        JSONObject playButton = content != null
                ? content.optJSONObject("musicPlayButtonRenderer") : null;
        JSONObject playNav = playButton != null
                ? playButton.optJSONObject("playNavigationEndpoint") : null;
        return videoIdFromNavigation(playNav);
    }

    private static String videoIdFromNavigation(JSONObject navigation) {
        if (navigation == null) return "";
        JSONObject watch = navigation.optJSONObject("watchEndpoint");
        if (watch == null) return "";
        String v = watch.optString("videoId", "");
        return isVideoId(v) ? v : "";
    }

    /** 單集 row 的第一段 metadata 就是「單集／Episode」等類型標籤。 */
    private static boolean isEpisodeItem(JSONObject item) {
        List<String> meta = metaParts(item, 1, false);
        if (meta.isEmpty()) return false;
        String first = meta.get(0).trim();
        return EPISODE_LABELS.contains(first)
                || EPISODE_LABELS.contains(first.toLowerCase(Locale.US));
    }

    private static String collectionKind(String browseId) {
        if (browseId == null || browseId.isEmpty()) return null;
        if (browseId.startsWith("MPRE")) return "album";
        if (browseId.startsWith("VL")) return "playlist";
        if (browseId.startsWith("UC")) return "artist";
        return null;
    }

    /** pageType 是不受介面語言影響的類型來源。回傳 null＝沒有 pageType（用
     *  browseId prefix fallback）；空字串＝有 pageType 但不是支援的音樂
     *  collection（個人頻道／Podcast 節目），應該跳過。 */
    private static String kindFromPageType(String pageType) {
        if (pageType == null || pageType.isEmpty()) return null;
        if ("MUSIC_PAGE_TYPE_ALBUM".equals(pageType)) return "album";
        if ("MUSIC_PAGE_TYPE_PLAYLIST".equals(pageType)) return "playlist";
        if ("MUSIC_PAGE_TYPE_ARTIST".equals(pageType)) return "artist";
        return "";
    }

    private static String collectionKindOf(JSONObject item, String browseId) {
        String pageType = pageTypeOf(item);
        if (!pageType.isEmpty()) return kindFromPageType(pageType);
        return collectionKind(browseId);
    }

    private static String pageTypeOf(JSONObject item) {
        String pageType = pageTypeFromNavigation(item.optJSONObject("navigationEndpoint"));
        if (!pageType.isEmpty()) return pageType;
        // musicCardShelfRenderer 用 onTap 而不是 navigationEndpoint。
        pageType = pageTypeFromNavigation(item.optJSONObject("onTap"));
        if (!pageType.isEmpty()) return pageType;

        JSONObject title = item.optJSONObject("title");
        JSONArray titleRuns = title != null ? title.optJSONArray("runs") : null;
        if (titleRuns != null) {
            for (int i = 0; i < titleRuns.length(); i++) {
                JSONObject run = titleRuns.optJSONObject(i);
                pageType = run != null
                        ? pageTypeFromNavigation(run.optJSONObject("navigationEndpoint")) : "";
                if (!pageType.isEmpty()) return pageType;
            }
        }

        JSONArray flex = item.optJSONArray("flexColumns");
        if (flex != null) {
            for (int i = 0; i < flex.length(); i++) {
                JSONObject col = flex.optJSONObject(i);
                JSONObject renderer = col != null
                        ? col.optJSONObject("musicResponsiveListItemFlexColumnRenderer") : null;
                JSONObject text = renderer != null ? renderer.optJSONObject("text") : null;
                JSONArray runs = text != null ? text.optJSONArray("runs") : null;
                if (runs == null) continue;
                for (int j = 0; j < runs.length(); j++) {
                    JSONObject run = runs.optJSONObject(j);
                    pageType = run != null
                            ? pageTypeFromNavigation(run.optJSONObject("navigationEndpoint")) : "";
                    if (!pageType.isEmpty()) return pageType;
                }
            }
        }
        return "";
    }

    private static String pageTypeFromNavigation(JSONObject navigation) {
        if (navigation == null) return "";
        JSONObject browse = navigation.optJSONObject("browseEndpoint");
        if (browse == null) return "";
        JSONObject supported = browse.optJSONObject("browseEndpointContextSupportedConfigs");
        JSONObject music = supported != null
                ? supported.optJSONObject("browseEndpointContextMusicConfig") : null;
        return music != null ? music.optString("pageType", "") : "";
    }

    private static boolean isVideoId(String v) {
        if (v == null || v.length() != 11) return false;
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_')) {
                return false;
            }
        }
        return true;
    }

    private static boolean isBrowseId(String v) {
        if (v == null || v.length() < 5 || v.length() > 80) return false;
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_')) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDurationText(String s) {
        if (s == null) return false;
        return s.matches("\\d{1,3}:\\d{2}(?::\\d{2})?");
    }

    private static int parseDurationSeconds(String s) {
        if (s == null || s.isEmpty()) return 0;
        String[] parts = s.split(":");
        try {
            if (parts.length == 2) {
                return Integer.parseInt(parts[0]) * 60 + Integer.parseInt(parts[1]);
            }
            if (parts.length == 3) {
                return Integer.parseInt(parts[0]) * 3600
                        + Integer.parseInt(parts[1]) * 60 + Integer.parseInt(parts[2]);
            }
        } catch (NumberFormatException ignored) {
        }
        return 0;
    }

    private static String join(List<String> parts, String separator) {
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part == null || part.isEmpty()) continue;
            if (sb.length() > 0) sb.append(separator);
            sb.append(part);
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------------
    // 播放器／串流解析
    // ---------------------------------------------------------------------

    private ResolvedStream resolve(String videoId) throws IOException, JSONException {
        return resolve(videoId, false);
    }

    private ResolvedStream resolve(String videoId, boolean preferAac) throws IOException, JSONException {
        return resolve(videoId, preferAac, null);
    }

    /** 每試下一個 client 之前檢查「有沒有被取代／超時」：三個 client 都失敗最壞要等成分鐘。 */
    static void checkResolveBudget(long deadlineMs, Cancel cancel, StringBuilder errors)
            throws IOException {
        if (cancel != null && cancel.cancelled()) throw new IOException("cancelled");
        if (System.currentTimeMillis() > deadlineMs) {
            throw new IOException("resolve timed out" + (errors.length() == 0 ? "" : ": " + errors));
        }
    }

    private ResolvedStream resolve(String videoId, boolean preferAac, Cancel cancel)
            throws IOException, JSONException {
        StreamResolver injected = streamResolver;
        if (injected != null) return injected.resolve(videoId, preferAac, cancel);
        StringBuilder errors = new StringBuilder();
        long deadline = System.currentTimeMillis() + RESOLVE_DEADLINE_MS;
        checkResolveBudget(deadline, cancel, errors);

        // 由「上次成功的 client」開始試：之前永遠先試 VISIONOS，它若長期失敗，
        // 每首歌都要白白多行一轉 TLS＋HTTP（舊機上動輒數秒）先輪到真正work那個。
        final String[] names = {"VISIONOS", "ANDROID", "IOS_PRODUCER"};
        int first = lastGoodClient;
        for (int k = 0; k < names.length; k++) {
            int idx = (first + k) % names.length;
            if (k > 0) checkResolveBudget(deadline, cancel, errors);
            long t0 = System.currentTimeMillis();
            try {
                ResolvedStream stream;
                if (idx == 0) {
                    stream = resolveVisionOs(videoId, ensureVisitorData(false), preferAac);
                } else if (idx == 1) {
                    stream = resolveAndroid(videoId, preferAac);
                } else {
                    stream = resolveIosProducer(videoId, preferAac);
                }
                if (stream != null) {
                    lastGoodClient = idx;
                    Log.i(TAG, names[idx] + " resolve ok in " + (System.currentTimeMillis() - t0) + "ms");
                    return stream;
                }
                appendResolveError(errors, names[idx] + ": no direct stream");
            } catch (Exception e) {
                appendResolveError(errors, names[idx] + ": " + describe(e));
                Log.w(TAG, names[idx] + " resolve failed for " + videoId + " after "
                        + (System.currentTimeMillis() - t0) + "ms", e);
            }
        }

        throw new IOException(errors.length() == 0 ? "no playable stream" : errors.toString());
    }

    private static void appendResolveError(StringBuilder sb, String message) {
        if (sb.length() > 0) sb.append("; ");
        sb.append(message);
    }

    private static String describe(Exception e) {
        String message = e.getMessage();
        return message != null && !message.isEmpty() ? message : e.toString();
    }

    private synchronized String ensureVisitorData(boolean force) throws IOException, JSONException {
        long now = System.currentTimeMillis();
        if (!force && visitorData != null && !visitorData.isEmpty()
                && now - visitorDataAtMs < VISITOR_DATA_TTL_MS) {
            return visitorData;
        }
        // search response 的 responseContext 會帶一個新 visitorData；用「music」
        // 做一次輕量搜尋就夠，不需要額外 endpoint。
        parseSearchResponse(searchRaw("music"));
        if (visitorData == null || visitorData.isEmpty()) {
            throw new IOException("visitorData unavailable");
        }
        return visitorData;
    }

    private void updateVisitorData(JSONObject root) {
        JSONObject responseContext = root.optJSONObject("responseContext");
        if (responseContext == null) return;
        String vd = responseContext.optString("visitorData", "");
        if (!vd.isEmpty()) {
            visitorData = vd;
            visitorDataAtMs = System.currentTimeMillis();
        }
    }

    private ResolvedStream resolveVisionOs(String videoId, String vd, boolean preferAac)
            throws IOException, JSONException {
        JSONObject client = new JSONObject();
        client.put("clientName", "VISIONOS");
        client.put("clientVersion", VISIONOS_CLIENT_VERSION);
        client.put("hl", effectiveHl());
        putRegion(client);
        client.put("osName", "VISION_OS");
        client.put("osVersion", "1.3");
        client.put("deviceMake", "Apple");
        client.put("deviceModel", "RealityDevice14,1");
        client.put("visitorData", vd);

        JSONObject playbackContext = new JSONObject();
        playbackContext.put("contentPlaybackContext",
                new JSONObject().put("signatureTimestamp", 20000));

        JSONObject body = new JSONObject();
        body.put("context", new JSONObject().put("client", client));
        body.put("videoId", videoId);
        body.put("contentCheckOk", true);
        body.put("racyCheckOk", true);
        body.put("playbackContext", playbackContext);

        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("Content-Type", "application/json; charset=UTF-8");
        headers.put("X-YouTube-Client-Name", "101");
        headers.put("X-YouTube-Client-Version", VISIONOS_CLIENT_VERSION);
        headers.put("X-Goog-Visitor-Id", vd);
        headers.put("Origin", MUSIC_ORIGIN);
        headers.put("Referer", MUSIC_ORIGIN + "/");
        headers.put("User-Agent", VISIONOS_UA);

        String raw = postJson("youtube-player-visionos",
                MUSIC_ORIGIN + "/youtubei/v1/player?prettyPrint=false", body.toString(), headers);
        return parsePlayerResponse(raw, "VISIONOS_" + VISIONOS_CLIENT_VERSION.replace('.', '_'), VISIONOS_UA, preferAac);
    }

    private ResolvedStream resolveAndroid(String videoId, boolean preferAac)
            throws IOException, JSONException {
        JSONObject client = new JSONObject();
        client.put("clientName", "ANDROID");
        client.put("clientVersion", ANDROID_CLIENT_VERSION);
        client.put("hl", effectiveHl());
        putRegion(client);
        client.put("osName", "Android");
        client.put("osVersion", "11");
        client.put("androidSdkVersion", "30");

        JSONObject body = new JSONObject();
        body.put("context", new JSONObject().put("client", client));
        body.put("videoId", videoId);
        body.put("contentCheckOk", true);
        body.put("racyCheckOk", true);

        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("Content-Type", "application/json; charset=UTF-8");
        headers.put("X-YouTube-Client-Name", "3");
        headers.put("X-YouTube-Client-Version", ANDROID_CLIENT_VERSION);
        headers.put("Origin", YOUTUBE_ORIGIN);
        headers.put("Referer", YOUTUBE_ORIGIN + "/");
        headers.put("User-Agent", ANDROID_UA);

        String raw = postJson("youtube-player-android",
                YOUTUBE_ORIGIN + "/youtubei/v1/player?prettyPrint=false", body.toString(), headers);
        return parsePlayerResponse(raw, "ANDROID_" + ANDROID_CLIENT_VERSION.replace('.', '_'), ANDROID_UA, preferAac);
    }

    private ResolvedStream resolveIosProducer(String videoId, boolean preferAac)
            throws IOException, JSONException {
        JSONObject client = new JSONObject();
        client.put("clientName", "IOS_PRODUCER");
        client.put("clientVersion", IOS_PRODUCER_CLIENT_VERSION);
        client.put("hl", effectiveHl());
        putRegion(client);
        client.put("osName", "iPhone");
        client.put("osVersion", "18.6.2.22G100");
        client.put("deviceMake", "Apple");
        client.put("deviceModel", "iPhone16,2");

        JSONObject body = new JSONObject();
        body.put("context", new JSONObject().put("client", client));
        body.put("videoId", videoId);
        body.put("contentCheckOk", true);
        body.put("racyCheckOk", true);

        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("Content-Type", "application/json; charset=UTF-8");
        headers.put("X-YouTube-Client-Name", "92");
        headers.put("X-YouTube-Client-Version", IOS_PRODUCER_CLIENT_VERSION);
        headers.put("Origin", YOUTUBE_ORIGIN);
        headers.put("Referer", YOUTUBE_ORIGIN + "/");
        headers.put("User-Agent", IOS_PRODUCER_UA);

        String raw = postJson("youtube-player-ios-producer",
                YOUTUBE_ORIGIN + "/youtubei/v1/player?prettyPrint=false", body.toString(), headers);
        return parsePlayerResponse(raw, "IOS_PRODUCER_" + IOS_PRODUCER_CLIENT_VERSION.replace('.', '_'), IOS_PRODUCER_UA, preferAac);
    }

    private ResolvedStream parsePlayerResponse(String raw, String clientName, String userAgent,
            boolean preferAac) throws IOException, JSONException {
        JSONObject root = new JSONObject(raw);
        JSONObject playability = root.optJSONObject("playabilityStatus");
        String status = playability != null ? playability.optString("status", "") : "";
        if (!"OK".equals(status)) {
            String reason = playability != null ? playability.optString("reason", "") : "";
            throw new IOException(clientName + " " + status
                    + (reason.isEmpty() ? "" : ": " + reason));
        }

        JSONObject details = root.optJSONObject("videoDetails");
        String title = details != null ? details.optString("title", "") : "";
        int duration = 0;
        if (details != null) {
            try {
                duration = Integer.parseInt(details.optString("lengthSeconds", "0"));
            } catch (NumberFormatException ignored) {
            }
        }

        JSONObject streaming = root.optJSONObject("streamingData");
        if (streaming == null) {
            throw new IOException(clientName + ": no streamingData");
        }
        Format format = pickFormat(streaming, qualitySetting, preferAac);
        if (format == null) {
            throw new IOException(clientName + ": no direct media URL");
        }
        return new ResolvedStream(format.url, title, userAgent, extensionFor(format.mimeType),
                clientName, duration, format.itag, format.bitrate, format.mimeType);
    }

    private static Format pickFormat(JSONObject streaming, String quality, boolean preferAac) {
        Format audio = pickBestAudio(streaming.optJSONArray("adaptiveFormats"), quality, preferAac);
        if (audio != null) return audio;
        return pickProgressive(streaming.optJSONArray("formats"), quality, preferAac);
    }

    private static Format pickBestAudio(JSONArray formats, String quality, boolean preferAac) {
        if (formats == null) return null;
        Format best = null;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < formats.length(); i++) {
            JSONObject f = formats.optJSONObject(i);
            if (f == null) continue;
            String url = f.optString("url", "");
            if (url.isEmpty()) continue;
            String mime = f.optString("mimeType", "").toLowerCase(Locale.US);
            if (!mime.startsWith("audio/")) continue;
            int itag = f.optInt("itag", 0);
            int bitrate = f.optInt("bitrate", 0);
            int score = audioScore(itag, bitrate, quality)
                    + (preferAac ? (mime.contains("mp4") ? 2_000_000 : -2_000_000) : 0);
            if (best == null || score > bestScore) {
                best = new Format(url, mime, itag, bitrate);
                bestScore = score;
            }
        }
        return best;
    }

    private static int audioScore(int itag, int bitrate, String quality) {
        int tier;
        if (QUALITY_BEST.equals(quality)) {
            switch (itag) {
                case 251: tier = 900_000; break; // Opus 160k
                case 140: tier = 800_000; break; // AAC 128k
                case 250: tier = 700_000; break; // Opus 70k
                case 139: tier = 600_000; break; // AAC 48k
                case 249: tier = 500_000; break; // Opus 50k
                default: tier = 0; break;
            }
        } else if (QUALITY_LOW.equals(quality)) {
            switch (itag) {
                case 139: tier = 900_000; break; // AAC 48k（舊機最穩）
                case 249: tier = 800_000; break; // Opus 50k
                case 250: tier = 700_000; break; // Opus 70k
                case 140: tier = 600_000; break; // AAC 128k
                case 251: tier = 500_000; break; // Opus 160k
                default: tier = 0; break;
            }
        } else if (QUALITY_MEDIUM.equals(quality)) {
            switch (itag) {
                case 139: tier = 900_000; break; // AAC 48k
                case 249: tier = 800_000; break; // Opus 50k
                case 250: tier = 700_000; break; // Opus 70k
                case 140: tier = 600_000; break; // AAC 128k
                case 251: tier = 500_000; break; // Opus 160k
                default: tier = 0; break;
            }
        } else {
            // auto / high：AAC 128k 優先，舊 MediaPlayer 最穩。
            switch (itag) {
                case 140: tier = 900_000; break; // AAC 128k
                case 139: tier = 800_000; break; // AAC 48k
                case 251: tier = 700_000; break; // Opus 160k
                case 250: tier = 600_000; break; // Opus 70k
                case 249: tier = 500_000; break; // Opus 50k
                default: tier = 0; break;
            }
        }
        return tier + Math.min(bitrate, 999_999);
    }

    private static Format pickProgressive(JSONArray formats, String quality, boolean preferAac) {
        if (formats == null) return null;
        Format best = null;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < formats.length(); i++) {
            JSONObject f = formats.optJSONObject(i);
            if (f == null) continue;
            String url = f.optString("url", "");
            if (url.isEmpty()) continue;
            String mime = f.optString("mimeType", "").toLowerCase(Locale.US);
            if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue;
            int itag = f.optInt("itag", 0);
            int bitrate = f.optInt("bitrate", 0);
            int score;
            if (itag == 18) score = 900_000;
            else if (itag == 22) score = 800_000;
            else score = Math.min(bitrate, 999_999);
            if (QUALITY_LOW.equals(quality)) score -= 10_000;
            if (best == null || score > bestScore) {
                best = new Format(url, mime, itag, bitrate);
                bestScore = score;
            }
        }
        return best;
    }

    private static String extensionFor(String mimeType) {
        String mime = mimeType == null ? "" : mimeType.toLowerCase(Locale.US);
        if (mime.startsWith("audio/mp4")) return ".m4a";
        if (mime.contains("webm")) return ".webm";
        if (mime.startsWith("audio/")) return ".m4a";
        if (mime.contains("mp4")) return ".mp4";
        return ".mp4";
    }

    // ---------------------------------------------------------------------
    // 設定
    // ---------------------------------------------------------------------

    /** Android 系統語言（不是 app 自己的 Locale.getDefault()：用戶改系統語言即跟）。
     *  JVM 單元測試用 android.jar stub 會擲 RuntimeException，退回 JVM 預設。 */
    static Locale systemLocale() {
        try {
            Locale l = android.content.res.Resources.getSystem().getConfiguration().locale;
            if (l != null && l.getLanguage() != null && !l.getLanguage().isEmpty()) return l;
        } catch (Throwable ignored) {
            // 非 Android 環境
        }
        return Locale.getDefault();
    }

    /** Locale → YouTube hl。舊 ISO 碼（iw／in／ji）轉回新碼；中文按地區／文字分 zh-TW／zh-HK／zh-CN。 */
    static String hlFromLocale(Locale locale) {
        String lang = locale == null ? "" : locale.getLanguage();
        String country = locale == null ? "" : locale.getCountry();
        if (country != null) country = country.toUpperCase(Locale.US);
        String script = locale == null ? "" : locale.getScript();
        if (lang == null || lang.isEmpty()) return "en";
        if ("iw".equals(lang)) return "he";
        if ("in".equals(lang)) return "id";
        if ("ji".equals(lang)) return "yi";
        if ("zh".equals(lang)) {
            if ("TW".equals(country)) return "zh-TW";
            if ("HK".equals(country) || "MO".equals(country)) return "zh-HK";
            if ("Hant".equalsIgnoreCase(script)) return "zh-TW";
            return "zh-CN";
        }
        return lang;
    }

    private String effectiveHl() {
        String s = hlSetting;
        if (s != null && !s.isEmpty()) return s;
        return hlFromLocale(systemLocale());
    }

    /** gl：手動設定優先；否則用 IP 偵測到的國家。未知回 ""（呼叫方不送 gl，YouTube 自己按 IP 判斷）。 */
    private String effectiveGl() {
        String s = glSetting;
        if (s != null && !s.isEmpty()) return s;
        maybeRefreshRegion();
        return detectedGl;
    }

    private void putRegion(JSONObject client) throws JSONException {
        String gl = effectiveGl();
        if (gl != null && !gl.isEmpty()) client.put("gl", gl);
    }

    // ---------------------------------------------------------------------
    // 地區：跟 IP
    // ---------------------------------------------------------------------

    /** IP → 國家碼（ISO 3166-1 alpha-2，大寫）。測試可注入。 */
    interface RegionDetector {
        String detect() throws IOException;
    }

    void setRegionDetectorForTest(RegionDetector detector) {
        this.regionDetector = detector;
        this.detectedGl = "";
        this.detectedGlAtMs = 0L;
        this.regionAttemptMs = 0L;
    }

    /** 同步做一次偵測（測試用）。 */
    boolean refreshRegionNowForTest() {
        return refreshRegion(regionDetector);
    }

    private void maybeRefreshRegion() {
        final RegionDetector d = regionDetector;
        if (d == null) return;
        long now = System.currentTimeMillis();
        boolean fresh = !detectedGl.isEmpty() && now - detectedGlAtMs < REGION_TTL_MS;
        if (fresh) return;
        if (regionAttemptMs != 0 && now - regionAttemptMs < REGION_RETRY_MS) return;
        if (!regionInFlight.compareAndSet(false, true)) return;
        regionAttemptMs = now;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    refreshRegion(d);
                } finally {
                    regionInFlight.set(false);
                }
            }
        }, "YouTubeRegion");
        t.setDaemon(true);
        t.start();
    }

    private boolean refreshRegion(RegionDetector d) {
        if (d == null) return false;
        try {
            String cc = normalizeGl(d.detect());
            if (cc.isEmpty()) return false;
            detectedGl = cc;
            detectedGlAtMs = System.currentTimeMillis();
            prefs.edit().putString(PREF_GL_DETECTED, cc).putLong(PREF_GL_DETECTED_AT, detectedGlAtMs).apply();
            Log.i(TAG, "region from IP: " + cc);
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "region detect failed: " + e.getMessage());
            return false;
        }
    }

    /** 用 Cloudflare trace（loc=XX）與 country.is 由出口 IP 判斷國家；兩個都不必 key。 */
    static final class IpRegionDetector implements RegionDetector {
        private static final Pattern TRACE_LOC = Pattern.compile("(?m)^loc=([A-Za-z]{2})\\s*$");
        private static final Pattern JSON_COUNTRY = Pattern.compile("\"country\"\\s*:\\s*\"([A-Za-z]{2})\"");

        @Override
        public String detect() throws IOException {
            String[] urls = {"https://www.cloudflare.com/cdn-cgi/trace", "https://api.country.is/"};
            IOException last = null;
            for (String url : urls) {
                try {
                    String cc = parseCountry(getJson("region-ip", url, new LinkedHashMap<String, String>()));
                    if (cc != null) return cc;
                } catch (IOException e) {
                    last = e;
                }
            }
            throw last != null ? last : new IOException("no region in response");
        }

        static String parseCountry(String body) {
            if (body == null) return null;
            Matcher m = TRACE_LOC.matcher(body);
            String cc = null;
            if (m.find()) cc = m.group(1);
            else {
                m = JSON_COUNTRY.matcher(body);
                if (m.find()) cc = m.group(1);
            }
            if (cc == null) return null;
            cc = cc.toUpperCase(Locale.US);
            // XX＝未知、T1＝Tor、ZZ＝保留：不是真地區
            return ("XX".equals(cc) || "T1".equals(cc) || "ZZ".equals(cc)) ? null : cc;
        }
    }

    private static boolean isValidHl(String value) {
        return value != null && value.matches("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*");
    }

    private static boolean isValidGl(String value) {
        return value != null && value.matches("[A-Za-z]{2}");
    }

    private static boolean isValidQuality(String value) {
        return QUALITY_AUTO.equals(value) || QUALITY_HIGH.equals(value)
                || QUALITY_MEDIUM.equals(value) || QUALITY_LOW.equals(value)
                || QUALITY_BEST.equals(value);
    }

    private static String normalizeHl(String raw) {
        if (raw == null) return "";
        String v = raw.trim();
        if (v.isEmpty() || "auto".equalsIgnoreCase(v)) return "";
        return isValidHl(v) ? v : "";
    }

    private static String normalizeGl(String raw) {
        if (raw == null) return "";
        String v = raw.trim();
        if (v.isEmpty() || "auto".equalsIgnoreCase(v)) return "";
        if (!isValidGl(v)) return "";
        return v.toUpperCase(Locale.US);
    }

    private static String normalizeQuality(String raw) {
        if (raw == null) return QUALITY_AUTO;
        String v = raw.trim().toLowerCase(Locale.US);
        return isValidQuality(v) ? v : QUALITY_AUTO;
    }

    // ---------------------------------------------------------------------
    // 下載
    // ---------------------------------------------------------------------

    private final class DownloadTask implements Runnable {
        private final DownloadJob job;

        DownloadTask(DownloadJob job) {
            this.job = job;
        }

        @Override
        public void run() {
            runDownload(job);
        }
    }

    private void runDownload(DownloadJob job) {
        File tmp = null;
        boolean success = false;
        try {
            if (job.cancelRequested) { // 排隊時已被取消
                job.state = "cancelled";
                job.finishedAt = System.currentTimeMillis();
                success = true; // 不要落 finally 的 error 分支
                return;
            }
            job.state = "downloading";
            ResolvedStream stream = resolve(job.videoId, true, new Cancel() {
                @Override
                public boolean cancelled() {
                    return job.cancelRequested;
                }
            });
            String title = job.title;
            if (title.isEmpty()) title = stream.title;
            if (title == null || title.isEmpty()) title = job.videoId;

            String base = safeDownloadBase(job.artist, title, job.videoId);
            String ext = stream.extension == null || stream.extension.isEmpty()
                    ? ".m4a" : stream.extension;
            File dir = AudioCenter.LOCAL_MUSIC_DIR;
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("cannot create music folder");
            }

            File existing = findDownloadedFile(job.videoId);
            if (existing != null) {
                job.filename = existing.getName();
                job.alreadyExists = true;
                job.bytes = existing.length();
                job.totalBytes = job.bytes;
                job.state = "done";
                job.finishedAt = System.currentTimeMillis();
                success = true;
                return;
            }

            File dest = AudioCenter.uniqueFileFor(new File(dir, base + ext));
            tmp = new File(dir, dest.getName() + ".part");
            HttpURLConnection conn = null;
            try {
                conn = openMediaConnection(stream.url, stream.userAgent);
                int status = conn.getResponseCode();
                if (status != 200 && status != 206) {
                    throw new IOException("HTTP " + status);
                }
                long total = contentLength(conn);
                job.totalBytes = total;
                long usable = dir.getUsableSpace();
                if (total > 0 && usable > 0 && usable < total + DOWNLOAD_MIN_FREE_BYTES) {
                    throw new IOException("not enough free space");
                }

                InputStream in = new BufferedInputStream(conn.getInputStream(), DOWNLOAD_BUFFER);
                FileOutputStream fos = null;
                try {
                    fos = new FileOutputStream(tmp);
                    byte[] buffer = new byte[DOWNLOAD_BUFFER];
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        if (job.cancelRequested || Thread.currentThread().isInterrupted()) {
                            throw new IOException("cancelled");
                        }
                        fos.write(buffer, 0, n);
                        job.bytes += n;
                    }
                } finally {
                    closeQuietly(fos);
                    closeQuietly(in);
                }
                // 連線中途斷（googlevideo URL 過期／網絡閃）時讀到 EOF 唔一定拋例外：長度對唔上就當失敗，
                // 否則殘缺檔會被 rename 入曲庫並標成 done（播到一半就斷）。total<=0（長度未知）時照舊。
                if (total > 0 && job.bytes != total) {
                    throw new IOException("incomplete download (" + job.bytes + "/" + total + " bytes)");
                }

                if (!tmp.renameTo(dest)) {
                    throw new IOException("failed to finalize downloaded file");
                }
                tmp = null;
                job.filename = dest.getName();
                job.state = "done";
                job.finishedAt = System.currentTimeMillis();
                libraryCachedAtMs = 0; // 下載完：library 清單要重新掃
                success = true;
                Log.i(TAG, "downloaded " + dest.getName() + " (" + job.bytes + " bytes)");
            } finally {
                if (conn != null) conn.disconnect();
            }
        } catch (Exception e) {
            job.finishedAt = System.currentTimeMillis();
            if (job.cancelRequested) {
                job.state = "cancelled";
                job.error = null;
                Log.i(TAG, "download cancelled: " + job.videoId);
            } else {
                job.error = describe(e);
                job.state = "error";
                Log.w(TAG, "download failed: " + job.videoId, e);
            }
        } finally {
            if (tmp != null) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            if (!success && "downloading".equals(job.state)) {
                job.state = "error";
                job.error = "cancelled";
                job.finishedAt = System.currentTimeMillis();
            }
        }
    }

    private static HttpURLConnection openMediaConnection(String urlStr, String userAgent)
            throws IOException {
        URL url = new URL(urlStr);
        NetLog.out("youtube-download", redactUrl(urlStr)); // signed URL 不入 event log
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(DOWNLOAD_CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(DOWNLOAD_READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(true);
        conn.setUseCaches(false);
        conn.setRequestMethod("GET");
        if (userAgent != null && !userAgent.isEmpty()) {
            conn.setRequestProperty("User-Agent", userAgent);
        }
        conn.setRequestProperty("Accept", "*/*");
        if (conn instanceof HttpsURLConnection) {
            BundledCaSsl.applyWith(conn, BundledCaSsl.tls12Factory());
        }
        return conn;
    }

    private static long contentLength(HttpURLConnection conn) {
        String raw = conn.getHeaderField("Content-Length");
        if (raw != null && !raw.isEmpty()) {
            try {
                return Long.parseLong(raw.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        int length = conn.getContentLength();
        return length >= 0 ? length : -1;
    }

    private static String safeDownloadBase(String artist, String title, String videoId) {
        String a = artist == null ? "" : artist.trim();
        String t = title == null ? "" : title.trim();
        String base = a.isEmpty() ? t : (t.isEmpty() ? a : a + " - " + t);
        if (base.isEmpty()) base = videoId;
        base = base.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        base = base.replaceAll("\\s+", " ").trim();
        base = truncateUtf8(base, 180);
        if (base.isEmpty()) base = videoId;
        return base + " [" + videoId + "]";
    }

    private static String truncateUtf8(String value, int maxBytes) {
        if (value == null) return "";
        if (value.getBytes(StandardCharsets.UTF_8).length <= maxBytes) return value;
        int end = value.length();
        while (end > 0) {
            String candidate = value.substring(0, end);
            if (candidate.getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
                return candidate.trim();
            }
            end--;
        }
        return "";
    }

    private static File findDownloadedFile(String videoId) {
        if (videoId == null || videoId.isEmpty()) return null;
        File[] files = AudioCenter.LOCAL_MUSIC_DIR.listFiles();
        if (files == null) return null;
        String marker = "[" + videoId + "]";
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            if (name.endsWith(".part")) continue;
            if (name.contains(marker)) return f;
        }
        return null;
    }

    private static void cleanupStaleParts() {
        File[] files = AudioCenter.LOCAL_MUSIC_DIR.listFiles();
        if (files == null) return;
        long cutoff = System.currentTimeMillis() - 60 * 60 * 1000L;
        for (File f : files) {
            if (f.isFile() && f.getName().endsWith(".part") && f.lastModified() < cutoff) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    private String nextJobId() {
        return Long.toHexString(System.currentTimeMillis()) + "-"
                + downloadSeq.incrementAndGet();
    }

    private DownloadJob findActiveJobLocked(String videoId) {
        for (DownloadJob job : downloadJobs.values()) {
            if (videoId.equals(job.videoId)
                    && ("queued".equals(job.state) || "downloading".equals(job.state))) {
                return job;
            }
        }
        return null;
    }

    private void cleanupJobsLocked() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, DownloadJob>> it = downloadJobs.entrySet().iterator();
        while (it.hasNext()) {
            DownloadJob job = it.next().getValue();
            if (job.finishedAt > 0 && now - job.finishedAt > DOWNLOAD_KEEP_MS) {
                it.remove();
            }
        }
        if (downloadJobs.size() > DOWNLOAD_MAX_JOBS) {
            Iterator<Map.Entry<String, DownloadJob>> trim = downloadJobs.entrySet().iterator();
            while (downloadJobs.size() > DOWNLOAD_MAX_JOBS && trim.hasNext()) {
                DownloadJob job = trim.next().getValue();
                if (job.finishedAt > 0) trim.remove();
            }
        }
    }

    private static HttpServer.ApiResponse downloadStartJson(DownloadJob job) {
        try {
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("jobId", job.jobId);
            out.put("state", job.state);
            out.put("alreadyExists", job.alreadyExists);
            if (job.filename != null) out.put("filename", job.filename);
            return HttpServer.ApiResponse.ok(out.toString());
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(describe(e)));
        }
    }

    private static JSONObject jobJson(DownloadJob job) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("jobId", job.jobId);
        o.put("videoId", job.videoId);
        o.put("title", job.title);
        o.put("state", job.state);
        o.put("bytes", job.bytes);
        o.put("totalBytes", job.totalBytes);
        o.put("filename", job.filename == null ? JSONObject.NULL : job.filename);
        o.put("error", job.error == null ? JSONObject.NULL : job.error);
        o.put("alreadyExists", job.alreadyExists);
        return o;
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
        }
    }

    // ---------------------------------------------------------------------
    // JSON 回應
    // ---------------------------------------------------------------------

    private static JSONArray songsJson(List<Song> songs) throws JSONException {
        JSONArray arr = new JSONArray();
        for (Song s : songs) {
            JSONObject o = new JSONObject();
            o.put("videoId", s.videoId);
            o.put("title", s.title);
            o.put("artist", s.artist);
            o.put("album", s.album);
            o.put("duration", s.durationText);
            o.put("durationSeconds", s.durationSeconds);
            o.put("thumbnail", s.thumbnailUrl);
            arr.put(o);
        }
        return arr;
    }

    private static JSONArray collectionsJson(List<Collection> items) throws JSONException {
        JSONArray arr = new JSONArray();
        for (Collection c : items) {
            JSONObject o = new JSONObject();
            o.put("browseId", c.browseId);
            o.put("title", c.title);
            o.put("subtitle", c.subtitle);
            o.put("thumbnail", c.thumbnailUrl);
            o.put("kind", c.kind);
            arr.put(o);
        }
        return arr;
    }

    // ---------------------------------------------------------------------
    // HTTPS GET / POST
    // ---------------------------------------------------------------------

    private static String getJson(String purpose, String urlStr, Map<String, String> headers)
            throws IOException {
        HttpURLConnection conn = null;
        boolean clean = false; // 成功讀完＝連線還給 pool（keep-alive），下個 request 省回 TLS handshake
        try {
            URL url = new URL(urlStr);
            NetLog.out(purpose, urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setUseCaches(false);
            if (headers != null) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    conn.setRequestProperty(entry.getKey(), entry.getValue());
                }
            }
            if (conn instanceof HttpsURLConnection) {
                BundledCaSsl.applyWith(conn, BundledCaSsl.tls12Factory());
            }
            int status = conn.getResponseCode();
            InputStream in = (status >= 200 && status < 300)
                    ? conn.getInputStream() : conn.getErrorStream();
            String text;
            try {
                text = in != null ? IOUtil.readFully(in) : "";
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                }
            }
            if (status < 200 || status >= 300) {
                throw new IOException("HTTP " + status + ": " + JsonUtil.truncate(text, 300));
            }
            clean = true;
            return text;
        } finally {
            if (conn != null && !clean) conn.disconnect();
        }
    }

    private static String postJson(String purpose, String urlStr, String body,
            Map<String, String> headers) throws IOException {
        HttpURLConnection conn = null;
        boolean clean = false;
        try {
            URL url = new URL(urlStr);
            NetLog.out(purpose, urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            if (headers != null) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    conn.setRequestProperty(entry.getKey(), entry.getValue());
                }
            }
            if (conn instanceof HttpsURLConnection) {
                BundledCaSsl.applyWith(conn, BundledCaSsl.tls12Factory());
            }

            byte[] bytes = body.getBytes("UTF-8");
            conn.setFixedLengthStreamingMode(bytes.length);
            OutputStream out = conn.getOutputStream();
            try {
                out.write(bytes);
            } finally {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }

            int status = conn.getResponseCode();
            InputStream in = (status >= 200 && status < 300)
                    ? conn.getInputStream() : conn.getErrorStream();
            String text;
            try {
                text = in != null ? IOUtil.readFully(in) : "";
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                }
            }
            if (status < 200 || status >= 300) {
                throw new IOException("HTTP " + status + ": " + JsonUtil.truncate(text, 300));
            }
            clean = true;
            return text;
        } finally {
            if (conn != null && !clean) conn.disconnect();
        }
    }
}
