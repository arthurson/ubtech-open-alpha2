package com.open.alpha2;

import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * 小智 AI「自己獨唱成首歌」：由 MCP tool self.media.sing_song 呼叫。
 *
 * 流程：
 * 1. 用 {@link YouTubeMusicController#mcpLyrics} 拎歌詞（有 query 就經
 *    lrclib 直接搜尋；無參數就唱目前播放中嘅歌；完全冇歌名／冇歌詞就
 *    用內置兒歌《小星星》做預設，保證「唱首歌」一定唱到成首）。
 * 2. {@link SingingPlan} 將歌詞整理成逐行編排（清理 metadata、分段停頓、
 *    音高／語速起伏）。
 * 3. 交畀 {@link TtsCenter#singLines} 用 Android TTS 逐行唱到最後一行；
 *    TtsCenter 會處理嘴燈、暫停 Vosk、被 speech/stop／雙鍵總停打斷。
 *
 * 行歌詞嘅 TTS 係同步阻塞（喺 MCP tools/call 自己嘅 background thread），
 * 所以 server 會等成首歌唱完先收回 tool result，唔會中途用雲端 TTS 蓋過
 * 本地獨唱；如果 server 超時提前送 TTS，XiaozhiBridge 亦會喺獨唱期間截走
 * 雲端音訊／前端播放事件。
 */
public final class SingingCenter {
    private static final String TAG = "SingingCenter";

    /** 完全冇指定歌名／冇目前歌曲／歌詞搵唔到時唱嘅預設歌。 */
    static final String DEFAULT_TITLE = "小星星";
    static final String DEFAULT_ARTIST = "兒歌";
    static final String DEFAULT_LYRICS =
            "一閃一閃亮晶晶\n"
            + "滿天都是小星星\n"
            + "掛在天上放光明\n"
            + "好像許多小眼睛\n"
            + "一閃一閃亮晶晶\n"
            + "滿天都是小星星";

    private volatile YouTubeMusicController youTubeMusic;
    private final TtsCenter ttsCenter;

    /** prepare() 成功嘅結果：歌名／歌手／已編排好嘅獨唱 plan。 */
    public static final class Prepared {
        public final String title;
        public final String artist;
        public final SingingPlan plan;

        Prepared(String title, String artist, SingingPlan plan) {
            this.title = title == null ? "" : title;
            this.artist = artist == null ? "" : artist;
            this.plan = plan;
        }
    }

    /** prepare() 結果：error 同 prepared 恰好一個非 null。 */
    public static final class PrepareResult {
        public final Prepared prepared;
        public final String error;

        private PrepareResult(Prepared prepared, String error) {
            this.prepared = prepared;
            this.error = error;
        }

        static PrepareResult ok(Prepared p) { return new PrepareResult(p, null); }
        static PrepareResult err(String message) { return new PrepareResult(null, message); }
    }

    public SingingCenter(YouTubeMusicController youTubeMusic, TtsCenter ttsCenter) {
        this.youTubeMusic = youTubeMusic;
        this.ttsCenter = ttsCenter;
    }

    /** XiaozhiBridge 經 setYouTubeMusic() 遲來補上歌詞工具（同一個 controller 單例）。 */
    public void setYouTubeMusic(YouTubeMusicController controller) {
        this.youTubeMusic = controller;
    }

    private static String argStr(JSONObject o, String key) {
        if (o == null || o.isNull(key)) return "";
        return o.optString(key, "").trim();
    }

    /**
     * 第一階段（唔會停音樂、唔會出聲）：解析歌曲、拎歌詞、砌好 plan。
     * 只有真正開始唱之前才由 XiaozhiBridge 停其他播放，所以搵唔到歌詞
     * 唔會無端端截停用戶正在聽嘅歌。
     */
    public PrepareResult prepare(JSONObject arguments) {
        if (ttsCenter == null || !ttsCenter.isReady()) {
            return PrepareResult.err("Android TTS is not ready - pick a TTS engine on the Speech tab first");
        }
        if (ttsCenter.isSinging()) {
            return PrepareResult.err("already singing a song - wait for it to finish or press stop first");
        }
        JSONObject args = arguments != null ? arguments : new JSONObject();
        String query = argStr(args, "query");
        String titleArg = argStr(args, "title");
        String artistArg = argStr(args, "artist");
        String videoId = argStr(args, "videoId");
        boolean explicit = !query.isEmpty() || !titleArg.isEmpty() || !videoId.isEmpty();

        JSONObject info = null;
        YouTubeMusicController yt = youTubeMusic;
        if (yt != null) {
            SonarCenter.McpResult lyrics = yt.mcpLyrics(args);
            if (lyrics != null && !lyrics.isError) {
                try {
                    info = new JSONObject(lyrics.resultText);
                } catch (JSONException e) {
                    if (explicit) {
                        return PrepareResult.err("lyrics lookup returned invalid data: " + e.getMessage());
                    }
                    info = null;
                }
            } else if (explicit) {
                String err = lyrics != null && lyrics.resultText != null
                        ? lyrics.resultText : "lyrics not found";
                return PrepareResult.err(err);
            }
            // 非 explicit（「唱首歌」冇歌名）搵唔到／目前冇歌播 → 下面用預設歌。
        } else if (explicit) {
            return PrepareResult.err("YouTube Music is not ready yet");
        }

        String title = "";
        String artist = "";
        String plain = "";
        String synced = "";
        if (info != null) {
            if (info.optBoolean("instrumental", false)) {
                if (explicit) {
                    return PrepareResult.err("that song is instrumental and has no lyrics to sing - try another song");
                }
                info = null;
            } else {
                title = argStr(info, "title");
                artist = argStr(info, "artist");
                plain = argStr(info, "plainLyrics");
                synced = argStr(info, "syncedLyrics");
                if (plain.isEmpty() && synced.isEmpty()) {
                    if (explicit) {
                        return PrepareResult.err("lyrics not found for that song - try another song name");
                    }
                    info = null;
                }
            }
        }

        if (info == null) {
            if (explicit) {
                String wanted = !query.isEmpty() ? query : (!titleArg.isEmpty() ? titleArg : videoId);
                return PrepareResult.err("lyrics not found for \"" + wanted + "\" - try another song name");
            }
            title = DEFAULT_TITLE;
            artist = DEFAULT_ARTIST;
            plain = DEFAULT_LYRICS;
            synced = "";
        } else {
            if (title.isEmpty()) {
                title = !titleArg.isEmpty() ? titleArg : (!query.isEmpty() ? query : "song");
            }
            if (artist.isEmpty()) artist = artistArg;
        }

        SingingPlan plan = SingingPlan.fromLyrics(plain, synced, title + "|" + artist);
        if (plan.isEmpty()) {
            if (explicit) {
                return PrepareResult.err("no singable lyrics found for \"" + title + "\" - try another song");
            }
            // 目前播放中嗰首搵到歌詞但完全無可唱文字：退回預設歌。
            title = DEFAULT_TITLE;
            artist = DEFAULT_ARTIST;
            plan = SingingPlan.fromLyrics(DEFAULT_LYRICS, "", title + "|" + artist);
        }
        if (plan.isEmpty()) {
            return PrepareResult.err("no singable lyrics found - try another song name");
        }
        Log.i(TAG, "prepared sing: " + title + " / " + artist + " lines=" + plan.size()
                + " lang=" + plan.languageTag());
        return PrepareResult.ok(new Prepared(title, artist, plan));
    }

    /**
     * 第二階段（阻塞）：真係用 Android TTS 逐行唱晒成首歌，或者唱到被
     * speech/stop／雙鍵總停打斷為止。正常情況喺 MCP tools/call 嘅背景
     * thread 呼叫，唔好放 main thread。
     */
    public SonarCenter.McpResult perform(Prepared prepared) {
        if (prepared == null || prepared.plan == null) {
            return SonarCenter.McpResult.err("no song is ready to sing");
        }
        if (ttsCenter == null) return SonarCenter.McpResult.err("Android TTS is not ready");
        if (ttsCenter.isSinging()) return SonarCenter.McpResult.err("already singing another song");
        Locale locale = localeForTag(prepared.plan.languageTag());
        int outcome;
        try {
            outcome = ttsCenter.singLines(prepared.plan.lines(), locale);
        } catch (Throwable t) {
            Log.w(TAG, "singLines failed", t);
            return SonarCenter.McpResult.err("singing failed: " + t.getMessage());
        }
        String label = prepared.artist.isEmpty()
                ? prepared.title : prepared.title + " - " + prepared.artist;
        if (outcome == TtsCenter.SING_COMPLETED) {
            return SonarCenter.McpResult.ok("finished singing the whole song \"" + label
                    + "\" completely by itself (" + prepared.plan.size()
                    + " lyric lines, solo a cappella).");
        }
        if (outcome == TtsCenter.SING_STOPPED) {
            return SonarCenter.McpResult.ok("singing \"" + label
                    + "\" was stopped by the user before the ending.");
        }
        if (outcome == TtsCenter.SING_BUSY) {
            return SonarCenter.McpResult.err("already singing another song");
        }
        if (outcome == TtsCenter.SING_NOT_READY) {
            return SonarCenter.McpResult.err("Android TTS is not ready");
        }
        return SonarCenter.McpResult.err("Android TTS failed while singing \"" + prepared.title + "\"");
    }

    static Locale localeForTag(String tag) {
        if (tag == null || tag.isEmpty()) return Locale.SIMPLIFIED_CHINESE;
        if ("zh-TW".equals(tag) || "zh-Hant".equals(tag)) return Locale.TRADITIONAL_CHINESE;
        if ("zh".equals(tag) || "zh-CN".equals(tag)) return Locale.SIMPLIFIED_CHINESE;
        if ("ja".equals(tag)) return Locale.JAPANESE;
        if ("ko".equals(tag)) return Locale.KOREAN;
        if ("ru".equals(tag)) return new Locale("ru");
        return Locale.ENGLISH;
    }
}
