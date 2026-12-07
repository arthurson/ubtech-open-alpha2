package com.open.alpha2;

import java.io.File;

/** JVM 測試用 AudioCenter：記錄 YouTubeMusicController 做過的呼叫。 */
public final class AudioCenter {
    static final File LOCAL_MUSIC_DIR =
            new File(System.getProperty("yt.test.musicdir", "/tmp/yt-test-music"));

    public volatile int playCalls;
    public volatile int stopCalls;
    public volatile String lastPlayUrl;
    public volatile String lastPlayVideoId;
    public volatile int lastPlayDurationSeconds;
    public volatile boolean playResult = true;
    /** 逐次 play 的結果（用完就回到 playResult）；測試「本機播放失敗→退回串流」。 */
    public volatile boolean[] playResultSequence;
    private int playSeqIdx;
    /** play 進行中（check 之後、return 之前）的 hook，用來模擬「並發的另一個請求」。 */
    public volatile Runnable duringPlay;

    public synchronized boolean playYouTubeStream(String url, String title, String videoId) {
        return playYouTubeStream(url, title, videoId, 0);
    }

    public synchronized boolean playYouTubeStream(String url, String title, String videoId,
            int durationSeconds) {
        playCalls++;
        lastPlayDurationSeconds = durationSeconds;
        lastPlayUrl = url;
        lastPlayVideoId = videoId;
        Runnable r = duringPlay;
        if (r != null) r.run();
        boolean[] seq = playResultSequence;
        if (seq != null && playSeqIdx < seq.length) return seq[playSeqIdx++];
        return playResult;
    }

    public HttpServer.ApiResponse localMusicStop() {
        stopCalls++;
        return HttpServer.ApiResponse.ok("{\"ok\":true}");
    }

    /** localMusicStatus() 回傳的 JSON（測試 mcpStatus 用；預設「沒有歌」）。 */
    public volatile String statusJson = "{\"ok\":true,\"hasTrack\":false,\"playing\":false,"
            + "\"positionMs\":0,\"durationMs\":0,\"name\":null,\"source\":null,\"videoId\":null,"
            + "\"lastError\":null,\"lastErrorVideoId\":null,\"stopSeq\":0}";

    public HttpServer.ApiResponse localMusicStatus() {
        return HttpServer.ApiResponse.ok(statusJson);
    }

    static File uniqueFileFor(File candidate) {
        if (!candidate.exists()) return candidate;
        String name = candidate.getName();
        int dot = name.lastIndexOf('.');
        String base = dot >= 0 ? name.substring(0, dot) : name;
        String ext = dot >= 0 ? name.substring(dot) : "";
        File parent = candidate.getParentFile();
        int n = 2;
        File next;
        do {
            next = new File(parent, base + " (" + n + ")" + ext);
            n++;
        } while (next.exists());
        return next;
    }
}
