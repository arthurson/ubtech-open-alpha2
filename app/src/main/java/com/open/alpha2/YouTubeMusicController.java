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
import java.util.Arrays;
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
import java.util.concurrent.atomic.AtomicLong;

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
    private static final String WEB_REMIX_VERSION = "1.20260707.12.00";
    private static final String WEB_REMIX_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0";
    private static final String VISIONOS_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_6) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Version/17.5 Safari/605.1.15";
    private static final String ANDROID_UA =
            "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip";
    private static final String IOS_PRODUCER_UA =
            "com.google.ios.youtubeproducer/0.10 (iPhone16,2; U; CPU iOS 18_6_2 like Mac OS X;)";

    /** visitorData 由 search response 拿；兩小時後當過期，播放前會重新攞一次。 */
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
    private static final String PREF_FAVORITES = "youtube_music_favorites_json";
    private static final int FAVORITES_MAX = 200;
    private static final int SUGGESTION_LIMIT = 8;
    private static final int LYRICS_CACHE_MAX = 30;

    private static final String QUALITY_AUTO = "auto";
    private static final String QUALITY_HIGH = "high";
    private static final String QUALITY_MEDIUM = "medium";
    private static final String QUALITY_LOW = "low";
    private static final String QUALITY_BEST = "best";

    /** 搜尋結果第二欄的類型標籤（不同 hl 會出不同語言）。只用來剝走標籤，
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

    /** Podcast 單集類型標籤；有 videoId 但唔想當歌放入歌曲清單。 */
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

    /** 歌詞快取：videoId -> lyricsResponse JSON 字串（LRU，最多 30 首）。 */
    private final Map<String, String> lyricsCache = new LinkedHashMap<String, String>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > LYRICS_CACHE_MAX;
        }
    };

    private volatile String visitorData;
    private volatile long visitorDataAtMs;
    private volatile String hlSetting;
    private volatile String glSetting;
    private volatile String qualitySetting;

    public YouTubeMusicController(Context context, AudioCenter audioCenter) {
        this.audioCenter = audioCenter;
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE);
        this.hlSetting = normalizeHl(prefs.getString(PREF_HL, ""));
        this.glSetting = normalizeGl(prefs.getString(PREF_GL, ""));
        this.qualitySetting = normalizeQuality(prefs.getString(PREF_QUALITY, QUALITY_AUTO));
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
        public final String kind; // album / playlist / artist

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

    private static final class BrowseResult {
        String browseId;
        String kind;
        String title;
        String subtitle;
        String thumbnailUrl;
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

    private static final class ResolvedStream {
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
        volatile String state = "queued"; // queued / downloading / done / error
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
    // Favorites storage（同電台收藏一樣：機身 SharedPreferences，多瀏覽器共用）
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
            Log.w(TAG, "favorites parse failed, reset", e);
            try {
                prefs.edit().remove(PREF_FAVORITES).apply();
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private void saveFavoritesLocked(List<JSONObject> list) {
        try {
            JSONArray arr = new JSONArray();
            int cap = Math.min(list.size(), FAVORITES_MAX);
            for (int i = 0; i < cap; i++) arr.put(list.get(i));
            prefs.edit().putString(PREF_FAVORITES, arr.toString()).apply();
        } catch (Throwable t) {
            Log.w(TAG, "favorites save failed", t);
        }
    }

    private static JSONArray favoritesJson(List<JSONObject> list) {
        JSONArray arr = new JSONArray();
        for (JSONObject o : list) arr.put(o);
        return arr;
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    // ---------------------------------------------------------------------
    // Lyrics（lrclib.net：免登入、社群歌詞；先 /api/get，唔中再 /api/search）
    // ---------------------------------------------------------------------

    private static JSONObject fetchLyrics(String title, String artist, String album, int duration)
            throws IOException, JSONException {
        if (title.isEmpty()) return null;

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
            int score = 0;
            if (!plain.isEmpty() || !synced.isEmpty()) score += 100;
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
        try {
            ResolvedStream stream = resolve(videoId, false);
            String title = (titleHint != null && !titleHint.trim().isEmpty())
                    ? titleHint.trim()
                    : (stream.title != null && !stream.title.isEmpty() ? stream.title : videoId);
            String proxyUrl = proxy.register(stream.url, stream.userAgent, stream.extension);
            boolean started = audioCenter.playYouTubeStream(proxyUrl, title, videoId);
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
            return HttpServer.ApiResponse.ok(out.toString());
        } catch (Exception e) {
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
        String title = ApiValidator.optionalNullable(query, "title");
        String artist = ApiValidator.optionalNullable(query, "artist");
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

    public HttpServer.ApiResponse downloadStatusResponse() {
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
            return HttpServer.ApiResponse.ok(out.toString());
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(describe(e)));
        }
    }

    // ---------------------------------------------------------------------
    // Search suggestions / favorites / lyrics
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

        String title = trimToEmpty(ApiValidator.optionalNullable(query, "title"));
        String artist = trimToEmpty(ApiValidator.optionalNullable(query, "artist"));
        String album = trimToEmpty(ApiValidator.optionalNullable(query, "album"));
        String subtitle = trimToEmpty(ApiValidator.optionalNullable(query, "subtitle"));
        String thumbnail = trimToEmpty(ApiValidator.optionalNullable(query, "thumbnail"));
        String duration = trimToEmpty(ApiValidator.optionalNullable(query, "duration"));
        int durationSeconds = 0;
        String durationRaw = ApiValidator.optionalNullable(query, "durationSeconds");
        if (durationRaw != null) {
            try {
                durationSeconds = Integer.parseInt(durationRaw.trim());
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
                if (existing != null) {
                    list.remove(existing);
                    favorite = false;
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
                }
                saveFavoritesLocked(list);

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
        String title = trimToEmpty(ApiValidator.optionalNullable(query, "title"));
        String artist = trimToEmpty(ApiValidator.optionalNullable(query, "artist"));
        String album = trimToEmpty(ApiValidator.optionalNullable(query, "album"));
        int duration = 0;
        String durationRaw = ApiValidator.optionalNullable(query, "duration");
        if (durationRaw != null) {
            try {
                duration = Integer.parseInt(durationRaw.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        if (title.isEmpty() && videoId.isEmpty()) {
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse("title or videoId is required"));
        }
        String cacheKey = !videoId.isEmpty() ? videoId : (title + "|" + artist);
        synchronized (lyricsCache) {
            String cached = lyricsCache.get(cacheKey);
            if (cached != null) return HttpServer.ApiResponse.ok(cached);
        }
        try {
            JSONObject result = fetchLyrics(title, artist, album, duration);
            if (result == null) {
                return HttpServer.ApiResponse.ok(JsonUtil.okFalse("lyrics not found"));
            }
            String json = result.toString();
            synchronized (lyricsCache) {
                lyricsCache.put(cacheKey, json);
            }
            return HttpServer.ApiResponse.ok(json);
        } catch (Exception e) {
            Log.w(TAG, "lyrics failed: " + title + " / " + artist, e);
            return HttpServer.ApiResponse.ok(JsonUtil.okFalse(
                    "YouTube lyrics failed: " + describe(e)));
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
    // Search / browse
    // ---------------------------------------------------------------------

    public SearchResults search(String query) throws IOException, JSONException {
        String raw = searchRaw(query);
        return parseSearchResponse(raw);
    }

    public BrowseResult browse(String browseId) throws IOException, JSONException {
        String raw = browseRaw(browseId);
        return parseBrowseResponse(raw, browseId);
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
        client.put("clientVersion", WEB_REMIX_VERSION);
        client.put("hl", effectiveHl());
        client.put("gl", effectiveGl());
        return new JSONObject().put("client", client);
    }

    private Map<String, String> webRemixHeaders() {
        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("Content-Type", "application/json; charset=UTF-8");
        headers.put("X-YouTube-Client-Name", "67");
        headers.put("X-YouTube-Client-Version", WEB_REMIX_VERSION);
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
            JSONObject shelf = browseSecondaryShelf(root, "musicShelfRenderer");
            if (shelf == null) shelf = findFirstObject(root, "musicShelfRenderer");
            parseTrackContents(shelf != null ? shelf.optJSONArray("contents") : null,
                    out.songs, false, out.subtitle, out.title, null);
        } else if ("playlist".equals(out.kind)) {
            JSONObject shelf = browseSecondaryShelf(root, "musicPlaylistShelfRenderer");
            if (shelf == null) shelf = findFirstObject(root, "musicPlaylistShelfRenderer");
            parseTrackContents(shelf != null ? shelf.optJSONArray("contents") : null,
                    out.songs, false, "", "", null);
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
    // Search / browse JSON parsing helpers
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
        // 掛在 title.runs[].navigationEndpoint，而唔係 renderer 本身。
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

    /** 單集 row 的第一段 metadata 就係「單集／Episode」等類型標籤。 */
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

    /** pageType 係唔受介面語言影響嘅類型來源。回傳 null＝冇 pageType（用
     *  browseId prefix fallback）；空字串＝有 pageType 但唔係支援嘅音樂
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
        // musicCardShelfRenderer 用 onTap 而唔係 navigationEndpoint。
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
    // Player / stream resolution
    // ---------------------------------------------------------------------

    private ResolvedStream resolve(String videoId) throws IOException, JSONException {
        return resolve(videoId, false);
    }

    private ResolvedStream resolve(String videoId, boolean preferAac) throws IOException, JSONException {
        StringBuilder errors = new StringBuilder();

        try {
            String vd = ensureVisitorData(false);
            ResolvedStream stream = resolveVisionOs(videoId, vd, preferAac);
            if (stream != null) return stream;
            appendResolveError(errors, "VISIONOS: no direct audio");
        } catch (Exception e) {
            appendResolveError(errors, "VISIONOS: " + describe(e));
            Log.w(TAG, "VISIONOS resolve failed for " + videoId, e);
        }

        try {
            ResolvedStream stream = resolveAndroid(videoId, preferAac);
            if (stream != null) return stream;
            appendResolveError(errors, "ANDROID: no direct stream");
        } catch (Exception e) {
            appendResolveError(errors, "ANDROID: " + describe(e));
            Log.w(TAG, "ANDROID resolve failed for " + videoId, e);
        }

        try {
            ResolvedStream stream = resolveIosProducer(videoId, preferAac);
            if (stream != null) return stream;
            appendResolveError(errors, "IOS_PRODUCER: no direct stream");
        } catch (Exception e) {
            appendResolveError(errors, "IOS_PRODUCER: " + describe(e));
            Log.w(TAG, "IOS_PRODUCER resolve failed for " + videoId, e);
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
        client.put("clientVersion", "0.1");
        client.put("hl", effectiveHl());
        client.put("gl", effectiveGl());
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
        headers.put("X-YouTube-Client-Version", "0.1");
        headers.put("X-Goog-Visitor-Id", vd);
        headers.put("Origin", MUSIC_ORIGIN);
        headers.put("Referer", MUSIC_ORIGIN + "/");
        headers.put("User-Agent", VISIONOS_UA);

        String raw = postJson("youtube-player-visionos",
                MUSIC_ORIGIN + "/youtubei/v1/player?prettyPrint=false", body.toString(), headers);
        return parsePlayerResponse(raw, "VISIONOS_0_1", VISIONOS_UA, preferAac);
    }

    private ResolvedStream resolveAndroid(String videoId, boolean preferAac)
            throws IOException, JSONException {
        JSONObject client = new JSONObject();
        client.put("clientName", "ANDROID");
        client.put("clientVersion", "21.26.364");
        client.put("hl", effectiveHl());
        client.put("gl", effectiveGl());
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
        headers.put("X-YouTube-Client-Version", "21.26.364");
        headers.put("Origin", YOUTUBE_ORIGIN);
        headers.put("Referer", YOUTUBE_ORIGIN + "/");
        headers.put("User-Agent", ANDROID_UA);

        String raw = postJson("youtube-player-android",
                YOUTUBE_ORIGIN + "/youtubei/v1/player?prettyPrint=false", body.toString(), headers);
        return parsePlayerResponse(raw, "ANDROID_21_26_364", ANDROID_UA, preferAac);
    }

    private ResolvedStream resolveIosProducer(String videoId, boolean preferAac)
            throws IOException, JSONException {
        JSONObject client = new JSONObject();
        client.put("clientName", "IOS_PRODUCER");
        client.put("clientVersion", "0.10");
        client.put("hl", effectiveHl());
        client.put("gl", effectiveGl());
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
        headers.put("X-YouTube-Client-Version", "0.10");
        headers.put("Origin", YOUTUBE_ORIGIN);
        headers.put("Referer", YOUTUBE_ORIGIN + "/");
        headers.put("User-Agent", IOS_PRODUCER_UA);

        String raw = postJson("youtube-player-ios-producer",
                YOUTUBE_ORIGIN + "/youtubei/v1/player?prettyPrint=false", body.toString(), headers);
        return parsePlayerResponse(raw, "IOS_PRODUCER_0_10", IOS_PRODUCER_UA, preferAac);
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
    // Settings
    // ---------------------------------------------------------------------

    private String effectiveHl() {
        String s = hlSetting;
        if (s != null && !s.isEmpty()) return s;
        Locale locale = Locale.getDefault();
        String lang = locale.getLanguage();
        String country = locale.getCountry();
        if (country != null) country = country.toUpperCase(Locale.US);
        if ("zh".equals(lang)) {
            if ("TW".equals(country)) return "zh-TW";
            if ("HK".equals(country) || "MO".equals(country)) return "zh-HK";
            return "zh-CN";
        }
        if (lang == null || lang.isEmpty()) return "en";
        return lang;
    }

    private String effectiveGl() {
        String s = glSetting;
        if (s != null && !s.isEmpty()) return s;
        String country = Locale.getDefault().getCountry();
        if (country != null) {
            country = country.toUpperCase(Locale.US);
            if (country.matches("[A-Z]{2}")) return country;
        }
        return "US";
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
    // Download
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
            job.state = "downloading";
            ResolvedStream stream = resolve(job.videoId, true);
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

                if (!tmp.renameTo(dest)) {
                    throw new IOException("failed to finalize downloaded file");
                }
                tmp = null;
                job.filename = dest.getName();
                job.state = "done";
                job.finishedAt = System.currentTimeMillis();
                success = true;
                Log.i(TAG, "downloaded " + dest.getName() + " (" + job.bytes + " bytes)");
            } finally {
                if (conn != null) conn.disconnect();
            }
        } catch (Exception e) {
            job.error = describe(e);
            job.state = "error";
            job.finishedAt = System.currentTimeMillis();
            Log.w(TAG, "download failed: " + job.videoId, e);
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
        NetLog.out("youtube-download", urlStr);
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
            BundledCaSsl.applyWith(conn,
                    new Tls12SocketFactory(BundledCaSsl.socketFactory()));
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
    // JSON responses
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
                BundledCaSsl.applyWith(conn,
                        new Tls12SocketFactory(BundledCaSsl.socketFactory()));
            }
            int status = conn.getResponseCode();
            InputStream in = (status >= 200 && status < 300)
                    ? conn.getInputStream() : conn.getErrorStream();
            String text = in != null ? IOUtil.readFully(in) : "";
            if (status < 200 || status >= 300) {
                throw new IOException("HTTP " + status + ": " + JsonUtil.truncate(text, 300));
            }
            return text;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String postJson(String purpose, String urlStr, String body,
            Map<String, String> headers) throws IOException {
        HttpURLConnection conn = null;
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
                BundledCaSsl.applyWith(conn,
                        new Tls12SocketFactory(BundledCaSsl.socketFactory()));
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
            String text = in != null ? IOUtil.readFully(in) : "";
            if (status < 200 || status >= 300) {
                throw new IOException("HTTP " + status + ": " + JsonUtil.truncate(text, 300));
            }
            return text;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
