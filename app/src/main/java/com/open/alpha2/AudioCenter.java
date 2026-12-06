package com.open.alpha2;

import android.content.Context;
import android.media.AudioManager;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import com.ubtechinc.alpha.hardware.DirectLedController;
import com.ubtechinc.alpha.hardware.ubx.UbxPlayer;

import java.util.Map;

/**
 * 本地音樂 + 網絡電台播放中心。
 *
 * 注意兩個刻意保留的耦合：
 * - 和 UbxPlayer 共用同一個實例 (動作配樂 stopVoice)，由 MainActivity 傳入；
 * - 隨機動作 id 經 Supplier 拿 (x random 短/長池在 MainActivity 那邊，
 *   MCP fuzzy + 語意路徑還正在用同一份，不拆散)。
 * 所有 synchronized 鎖由 MainActivity.this 轉做自己 (調用方全部經同一個
 * instance，互斥等價)；排程用傳入的 mainHandler (main looper)。
 */
public final class AudioCenter {
    private static final String TAG = "AudioCenter";

    private static final String PREF_MUSIC_FILLER_ACTION_ENABLED = "music_filler_action_enabled";

    /** 本地音樂暫停旗標：pause 置 true，resume/play/stop/completion 置 false。
     *  兩個 filler 循環都認呢個旗（見 startMusicFillerActionLoop/startSharedFillerLoop），
     *  暫停期間唔再觸發隨機動作；music 專用觸發（triggerMusicFillerAction）喺 worker
     *  thread 播之前會再驗一次，閂埋「pause 同 tick 撞車」嗰條罅。volatile，任一 thread 讀寫。 */
    private volatile boolean localMusicPaused = false;
    /** 網絡電台收藏：SharedPreferences 存 JSONArray 字串（含 name/country/stationuuid/url/url_resolved），上限見下。 */
    private static final String PREF_RADIO_FAVORITES = "radio_favorites_json";
    private static final int RADIO_FAVORITES_MAX = 100;

    private final Context appContext;
    private final UbxPlayer ubxPlayer;
    private final ActionDirect actionDirect;
    private final Handler mainHandler;
    private final LedCenter ledCenter;

    public AudioCenter(Context context, UbxPlayer ubxPlayer, ActionDirect actionDirect,
            Handler mainHandler, LedCenter ledCenter) {
        this.appContext = context.getApplicationContext();
        this.ubxPlayer = ubxPlayer;
        this.actionDirect = actionDirect;
        this.mainHandler = mainHandler;
        // disco 熄燈係全域 OFF，要叫 LedCenter 補返 pad/wifi（見 discoLedJob）。
        this.ledCenter = ledCenter;
        // 遺言機制起步：見下面 discoWatchLoop
        try {
            mainHandler.post(discoWatchLoop);
        } catch (Throwable ignore) {
        }
    }

    private android.content.SharedPreferences prefs() {
        return appContext.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE);
    }

    // 本地音樂播放 (自訂放在 /mnt/internal_sd/music/ 的音樂檔, 不是
    // RingtoneManager 那些系統鈴聲) - 沿用 currentRingtonePlayer 完全相同的 pattern
    // (獨立一個 field, 不共用 currentRingtonePlayer, 因為兩者應該可以互不影響地
    // 各自停止/播放, 例如播放音樂期間都可以獨立播放一個系統提示音), 同樣用
    // STREAM_MUSIC + prepareAsync() + 播完自動 release()。
    static final java.io.File LOCAL_MUSIC_DIR = new java.io.File("/mnt/internal_sd/music");
    private static final java.util.Set<String> LOCAL_MUSIC_EXTENSIONS = new java.util.HashSet<>(
            java.util.Arrays.asList("mp3", "wav", "ogg", "m4a", "flac", "mp4", "webm"));

    private android.media.MediaPlayer currentMusicPlayer;

    /** 已經 onPrepared 嘅 music player（要持 this 鎖讀寫）。
     *  Android 5.x 嘅 native MediaPlayer 喺 Preparing 狀態下調 getDuration()／
     *  getCurrentPosition()／seekTo()／pause()／start() 唔會擲 exception，而係直接
     *  post MEDIA_ERROR(-38, 0)（INVALID_OPERATION）去 onError，onError 又會 release
     *  咗個 player——即係「播唔到、error -38」。YouTube 要經 proxy 行網絡先 prepare 完，
     *  window 好長，前端 status poll 一定撞中。所以所有 state 敏感嘅呼叫都要先睇呢個。 */
    private android.media.MediaPlayer preparedMusicPlayer;

    private boolean isMusicPlayerReadyLocked(android.media.MediaPlayer mp) {
        return mp != null && mp == preparedMusicPlayer;
    }

    /** 目前正在播放 (或正在 prepare) 的本地音樂檔名 (含副檔名), null = 沒有 -
     *  純粹提供給 audio/local_music/status 這個新 endpoint 顯示用, 不影響播放邏輯
     *  本身。和 currentRadioStationName 一樣的想法 - 播放狀態本身只要看
     *  currentMusicPlayer 就夠了, 這個 field 只是為了讓 UI 不用自己另外記住選了
     *  哪個檔名。*/
    private volatile String currentMusicTrackName;

    /** 目前 currentMusicPlayer 的來源："local"（/mnt/internal_sd/music/）或
     *  "youtube"（YouTube Music 經 InnerTube 解析）。null = 沒有載入任何東西。
     *  純粹給 audio/local_music/status 回給前端，讓音樂 tab 可以顯示來源／
     *  高亮 YouTube 搜尋結果；播放邏輯本身兩者共用同一個 MediaPlayer。 */
    private volatile String currentMusicSource;

    /** 目前 YouTube 播放的 videoId（source=="youtube" 時有效）；local 播放時 null。 */
    private volatile String currentYouTubeVideoId;
    /** resolve 時 YouTube 回報嘅歌長（ms，0＝未知）。
     *  呢部機嘅 FFmpeg player 播 DASH fragmented m4a（冇 sidx）時，getDuration() 只係「已經 parse 咗
     *  幾多個 fragment」嘅估算（見到 29954／59907／19969ms 呢啲 10 秒倍數），所以 status 用呢個校正。 */
    private volatile int currentYouTubeDurationMs;
    /** 最近一次 YouTube MediaPlayer 錯誤（status 無 track 時帶出，等面板分辨「播完」同「出錯」）。 */
    private volatile String lastMusicError;
    private volatile String lastMusicErrorVideoId;

    /** 明確停止世代號：經 public stopLocalMusicPlayback() 停親（pad 94 總停鍵、
     *  audio/local_music/stop、語音/MCP stop、轉電台前清場……）即 +1；自然播完
     *  （onCompletion）同開新歌唔郁。audio/local_music/status 照回，畀 browser
     *  play-all/random poll loop 分辨「播完」（跟住播下一首）同「俾人停咗」
     *  （熄 mode，唔接歌）。int 夠用到下次開機（每次停先 +1）。 */
    private int musicStopSeq = 0;

    // -- Audio Spectrum --------------------------------------
    // 用 android.media.audiofx.Visualizer 綁定 currentMusicPlayer 的 audio session
    // 開啟 FFT 擷取, 將取得的頻譜壓縮成
    // MUSIC_SPECTRUM_BANDS 條 band, 提供給 audio/local_music/spectrum endpoint 輪詢,
    // 前端 canvas 畫 bar。生命週期完全跟隨 MediaPlayer: playLocalMusicFile() prepare
    // 時建立, stop/completion/error 時 release。
    private static final int MUSIC_SPECTRUM_BANDS = 24;
    private android.media.audiofx.Visualizer musicVisualizer;
    /** 最近一次 FFT 算出來的頻譜 (0-255 x MUSIC_SPECTRUM_BANDS 條)。volatile 就夠 -
     *  每個 element 獨立讀寫, 前端拿到稍微過時的一幀完全無所謂。 */
    private final int[] musicSpectrumBands = new int[MUSIC_SPECTRUM_BANDS];
    /** FFT bin -> band 的對照表, 第一次收到 FFT 數據時才建立 (需要知道 samplingRate)。 */
    private int[] musicSpectrumBinMap = null;

    /** FFT raw bytes (re0,im0,re1,im1,... 交錯排列) -> MUSIC_SPECTRUM_BANDS 條
     *  magnitude, 用 log 頻率分佈 (低頻窄高頻闊, 貼近聽感) + 輕微增益補償高頻
     *  (音樂能量天生集中在低頻, 不補償的話只有前幾條會動)。*/
    private void updateMusicSpectrumFromFft(byte[] fft, int samplingRate) {
        if (fft == null || fft.length < 4) return;
        discoLastCallbackMs = SystemClock.elapsedRealtime();
        if (musicSpectrumBinMap == null) {
            buildMusicSpectrumBinMap(samplingRate, fft.length / 2);
            if (musicSpectrumBinMap == null) return;
        }
        int bins = fft.length / 2;
        for (int b = 0; b < MUSIC_SPECTRUM_BANDS; b++) {
            int from = musicSpectrumBinMap[b];
            int to = musicSpectrumBinMap[b + 1];
            if (to <= from) { to = from + 1; }
            double peak = 0;
            for (int i = from; i < to && i < bins; i++) {
                double re = fft[2 * i];
                double im = fft[2 * i + 1];
                double mag = Math.sqrt(re * re + im * im);
                if (mag > peak) peak = mag;
            }
            // 高頻補償: 第 b 條 band 乘 (1 + b/BANDS*1.5); 整體增益 1.2; clamp 0-255。
            double scaled = peak * (1.0 + 1.5 * b / MUSIC_SPECTRUM_BANDS) * 1.2;
            int v = (int) Math.min(255, scaled);
            musicSpectrumBands[b] = v;
        }
        discoOnSpectrumFrame();
    }

    // -- Disco LED --------------------------------------------------
    // 🪩 播歌嗰陣分開跟：頭係假立體聲 VU 表（左＝低頻量，右＝高頻量，
    // 各 0-4 粒，青色；真 L/R 攞唔到，mono mix only），
    // 眼跟人聲（存在感＋樂句起頭，1-7 純隨機）。
    // 後端跑：Visualizer callback（約 10Hz）經 DirectLedController 直推燈
    // （long 常亮、光度 9 最光），全程唔經 HTTP。
    // 24 格 band 真 log 均分（40Hz-16kHz）：左錶/鼓用 0-5，
    // 右錶/高頻用 10-23，眼用人聲 4-19。
    // 任何經呢個 visualizer 播嘅嘢都閃：本地/電台/小智播歌
    // 全部入同一個 visualizer（短鈴聲/TTS 唔經呢度，唔閃）。
    // 熄開關即熄頭+眼（嘴唔郁，留返畀 TTS）；停歌就停手（callback 冇咗）。
    private static final String PREF_DISCO_ENABLED = "music_disco_enabled";
    private volatile double discoBassRecentMax = 0;
    private volatile double discoHighRecentMax = 0;
    private volatile long discoLastFrameAtMs = 0;
    private volatile long discoLastPushAtMs = 0;
    private volatile long discoLastVuPushAtMs = 0;
    private volatile int discoLastMouthSpeed = -3; // 上次推出嘅嘴速度（-2＝熄，-3＝未知即推）
    private volatile long discoMouthQuietSinceMs = 0; // 呢轉靜音由幾時開始（連續靜 3 秒先真熄，唔好畀間奏chok熄）
    // pause 緊：pause() 之後 audio pipeline 仲有幾幀尾音，唔好攞嚟推燈
    // （否則眼會再閃、咀會續命）。resume／播新歌即清。
    private volatile boolean discoPauseHold = false;
    private volatile long discoEyeLedAtMs = 0; // 眼上次真係轉色（cadence 用）
    private volatile int discoLastVuLeft = -1; // 上次推出嘅頭表左右粒數（變先再推）
    private volatile int discoLastVuRight = -1;
    private volatile double discoVocalRecentMax = 0;
    private volatile double discoVocalPrev = 0;
    private final java.util.Random discoRandom = new java.util.Random();
    private static final double DISCO_SILENCE_MIN = 8;
    private static final double DISCO_SILENCE_RATIO = 0.12;
    private static final double DISCO_ONSET_MIN = 5;
    private static final double DISCO_ONSET_RATIO = 0.15; // 實測調校：0.25 太嚴漏四成拍，
    // 0.15 命中 85% 誤報 ~10%，0.12 誤報倍增（見 beat-sweep.py 愛情蝙蝠俠 30 秒數據）
    private static final double DISCO_PEAK_HALFLIFE_MS = 600;
    // 節流合流：眼拍子／頭 VU 各自 100ms 閘（頭+眼最多 2 個 ioctl 一轉）。
    private static final long DISCO_PUSH_INTERVAL_MS = 100;
    private static final long DISCO_VU_INTERVAL_MS = 100;
    private static final long DISCO_EYE_CADENCE_MS = 100; // 眼拍子節奏：同頭一樣行 100ms
    private static final double DISCO_VOCAL_FLOOR = 10;
    private static final double DISCO_VOCAL_PRESENCE_RATIO = 0.35;
    private static final int DISCO_BRIGHTNESS = 9;
    private static final int DISCO_HEAD_EFFECT_MS = 300; // 見下：短命燈效，唔用 MAX
    private static final int DISCO_EYE_EFFECT_MS = 500;
    // 燈效自帶過期（p7 runTime）：頭 300ms（100ms refresh 蓋過， steady state 睇落無分別），
    // 眼 500ms（100ms cadence 蓋過）。點解唔用 MAX：disco 每秒十幾次重寫一個永不過期
    // 嘅燈效，一首歌幾千個叠落去；舊驅動疑似逐個 allocation 唔放，爆嗰下硬 hang
    // 成部機（無 ANR、adb 齊死，用嗰陣正常、開過之後隨時發作）。短命＋密 refresh＝
    // 穩態一樣，stall 嗰陣自然熄唔會凍結，驅動嗰邊亦無嘢累積。

    /** Disco 開關 - prefs 持久化，預設關（同 filler 預設開唔同：燈亂閃預設唔著）。
     *  映射事件共用讀態（public 純讀，寫經 discoSet／toggleDisco）。 */
    public boolean isDiscoEnabled() {
        try {
            return prefs().getBoolean(PREF_DISCO_ENABLED, false);
        } catch (Throwable ignore) {
            return false;
        }
    }

    public HttpServer.ApiResponse discoGet() {
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"enabled\":" + isDiscoEnabled() + "}");
    }

    public HttpServer.ApiResponse discoSet(Map<String, String> query) {
        boolean enabled = ApiValidator.requireBoolean(query, "enabled");
        applyDiscoEnabled(enabled);
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"enabled\":" + enabled + "}");
    }

    /** 映射共用：節奏燈（disco）單鍵 toggle。恒 true（prefs 寫入即算做咗）。 */
    public synchronized boolean toggleDisco() {
        boolean next = !isDiscoEnabled();
        applyDiscoEnabled(next);
        return true;
    }

    private void applyDiscoEnabled(boolean enabled) {
        boolean was = isDiscoEnabled();
        prefs().edit().putBoolean(PREF_DISCO_ENABLED, enabled).apply();
        if (enabled) {
            discoFailStreak = 0; // 人手重開＝再俾一次機會
        } else {
            if (was) discoStopsNow(); // 即停：直接掂驅動（下面排隊嗰 part 照做埋）。
            discoPushOff(); // 閂＝頭+眼即熄（排緊隊嘅拍會因開關已關而丟走，見下）
        }
    }

    // Disco 推燈獨立線程：Visualizer callback 只做數學＋留低最新色即走，
    // 唔好喺 callback thread 度做 JNI open/ioctl/close（塞住會拖累成條
    // audio pipeline）。單線程＋合併：慢嗰陣丟走過時拍，永遠得一個等緊。
    // 連續失敗（驅動 wedged）就自動熄 disco 熔斷，唔好無限 hammer。
    private final java.util.concurrent.ExecutorService discoLedExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private final Object discoLedLock = new Object();
    private boolean discoLedBusy = false;
    private int discoPendingHead = -1; // -1＝無等緊；-2＝熄燈（閂 disco 用）
    private int discoPendingEye = -1;
    private int discoPendingMouth = -1; // -1＝無等緊；-2＝熄嘴；>=0＝呼吸速度 ms
    private int discoPendingHeadColor = -1; // 頭 VU 呢轉嘅色＋左右 mask
    private int discoPendingHeadP3 = 0;
    private int discoPendingHeadP4 = 0;
    private boolean discoHeadPending = false;
    private int discoPendingEyeColor = -1; // 眼拍子機呢轉嘅色＋左右 mask
    private int discoPendingEyeP3 = 0;
    private int discoPendingEyeP4 = 0;
    private boolean discoEyePending = false;
    private volatile int discoFailStreak = 0;
    // 系統燈（pad/wifi/mute）而家著唔著——跟 disco 燈一齊轉，唔係獨立狀態機。
    private volatile boolean discoSystemLightsOn = false;
    // 想要嘅狀態（電平），**由咀推**：mm>=0（有聲，咀呼吸緊）＝著，
    // mm==-2（停歌／pause／靜 3 秒）＝熄。唔靠 play/stop 事件。
    private volatile boolean discoSystemLightsLevel = false;
    private static final int DISCO_FAIL_DISABLE_AT = 10;

    // -- 遺言機制 ---------------------------------------------------
    // 之前幾次 hang 機全部靠 adb/logcat 捉，一斷 USB 就咩都無。
    // 而家 App 自己每 30 秒寫一行心跳去機身 sdcard（/mnt/internal_sd/
    // disco-watch.log），異常（熔斷、callback 停）即寫。死完 reboot 照
    // pull 得返，睇最後幾行就知死前發生咩事。~1ms 一次，唔覺。
    private static final java.io.File DISCO_WATCH_FILE =
            new java.io.File("/mnt/internal_sd/disco-watch.log");
    private static final long DISCO_WATCH_INTERVAL_MS = 30000;
    private volatile long discoWatchLastWriteMs = 0;
    private volatile long discoLastCallbackMs = 0;
    private volatile int discoPushCount = 0;

    private final Runnable discoWatchLoop = new Runnable() {
        @Override
        public void run() {
            try {
                discoWatchHeartbeat(SystemClock.elapsedRealtime());
            } catch (Throwable ignore) {
            }
            try {
                mainHandler.postDelayed(this, DISCO_WATCH_INTERVAL_MS);
            } catch (Throwable ignore) {
            }
        }
    };

    /** 30 秒心跳＋stall 偵測。邊條 thread 叫都得，絕不 throw。 */
    private void discoWatchHeartbeat(long now) {
        if (now - discoWatchLastWriteMs < DISCO_WATCH_INTERVAL_MS) return;
        discoWatchLastWriteMs = now;
        try {
            boolean hasPlayer;
            synchronized (this) {
                hasPlayer = currentMusicPlayer != null || currentRadioPlayer != null;
            }
            long cbGap = now - discoLastCallbackMs;
            StringBuilder sb = new StringBuilder();
            sb.append(now).append(" hb pushes=").append(discoPushCount)
                    .append(" fails=").append(discoFailStreak)
                    .append(" disco=").append(isDiscoEnabled())
                    .append(" playing=").append(hasPlayer);
            // 播緊歌但 3 秒收唔到 Visualizer callback＝audio pipeline 塞咗
            if (hasPlayer && discoLastCallbackMs > 0 && cbGap > 3000) {
                sb.append(" VISUALIZER-STALL ").append(cbGap).append("ms");
            }
            sb.append('\n');
            String line = sb.toString();
            try (java.io.Writer w = discoWatchWriter(true)) {
                w.write(line);
            }
            try {
                if (DISCO_WATCH_FILE.length() > 200 * 1024) {
                    try (java.io.Writer w2 = discoWatchWriter(false)) {
                        w2.write(line);
                    }
                }
            } catch (Throwable ignore) {
            }
        } catch (Throwable ignore) {
        }
    }

    /** 異常即寫一行（熔斷之類）。絕不 throw。 */
    private void discoWatchEvent(String msg) {
        try {
            try (java.io.Writer w = discoWatchWriter(true)) {
                w.write(SystemClock.elapsedRealtime() + " " + msg + '\n');
            }
        } catch (Throwable ignore) {
        }
    }

    /** disco watch log writer：明確 UTF-8（唔跟平台預設編碼），try-with-resources 用嚟保證寫失敗都閂 fd。 */
    private static java.io.Writer discoWatchWriter(boolean append) throws java.io.IOException {
        return new java.io.OutputStreamWriter(new java.io.FileOutputStream(DISCO_WATCH_FILE, append),
                java.nio.charset.StandardCharsets.UTF_8);
    }
    // 頭 VU 左右 0-4 粒對應 mask（左 P4 正序、右 P3 反序，第 5 粒留返畀 wifi）
    private static final int[] DISCO_LEFT_MASK = {0, 1, 3, 7, 15};
    private static final int[] DISCO_RIGHT_MASK = {0, 16, 24, 28, 30};
    private static final int DISCO_HEAD_COLOR = 6; // 頭錶固定青色

    /** 能量轉 0-4 粒：靜音 floor 以下即 0（全滅），否則按 recent 比例 1-4。 */
    private static int vuCount(double level, double recent) {
        if (recent <= 0 || level < Math.max(DISCO_SILENCE_MIN, recent * DISCO_SILENCE_RATIO)) {
            return 0;
        }
        int c = (int) Math.round(level * 4.0 / recent);
        if (c < 1) c = 1;
        if (c > 4) c = 4;
        return c;
    }

    /** 眼拍子機專用：排一轉眼燈（最新色＋左右 mask，舊拍直接冚）。
     *  跑喺 Visualizer callback thread，絕不 block。 */
    private void discoPushEyes(int color, int p3, int p4) {
        Runnable job = null;
        synchronized (discoLedLock) {
            discoPendingEyeColor = color;
            discoPendingEyeP3 = p3;
            discoPendingEyeP4 = p4;
            discoEyePending = true;
            if (discoLedBusy) return;
            discoLedBusy = true;
            job = discoLedJob;
        }
        if (job != null) {
            try {
                discoLedExecutor.execute(job);
            } catch (Throwable ignore) {
                synchronized (discoLedLock) {
                    discoLedBusy = false;
                }
            }
        }
    }

    /** 頭 VU 專用：排一轉頭燈（青色＋左右粒數 mask，舊拍直接冚）。
     *  跑喺 Visualizer callback thread，絕不 block。 */
    private void discoPushHeadVu(int left, int right) {
        Runnable job = null;
        synchronized (discoLedLock) {
            discoPendingHeadColor = DISCO_HEAD_COLOR;
            discoPendingHeadP3 = DISCO_RIGHT_MASK[right];
            discoPendingHeadP4 = DISCO_LEFT_MASK[left];
            discoHeadPending = true;
            if (discoLedBusy) return;
            discoLedBusy = true;
            job = discoLedJob;
        }
        if (job != null) {
            try {
                discoLedExecutor.execute(job);
            } catch (Throwable ignore) {
                synchronized (discoLedLock) {
                    discoLedBusy = false;
                }
            }
        }
    }

    /** 嘴專用：排一個嘴狀態（-2＝熄，>=0＝呼吸速度；變先排）。同條線程做。 */
    private void discoPushMouth(int speed) {
        Runnable job = null;
        synchronized (discoLedLock) {
            discoPendingMouth = speed;
            if (discoLedBusy) return;
            discoLedBusy = true;
            job = discoLedJob;
        }
        if (job != null) {
            try {
                discoLedExecutor.execute(job);
            } catch (Throwable ignore) {
                synchronized (discoLedLock) {
                    discoLedBusy = false;
                }
            }
        }
    }

    /** 閂 disco 專用：排一個熄燈（-2），冚過排緊隊嘅拍；同條線程做，唔會打架。
     *  嘴都一齊熄（TTS 播緊嗰陣唔熄，留返畀佢，下次講嘢會自己再著）。
     *  連舊拍啲 flag 一齊清——唔清嘅話 pause 嗰刻撞啱有粒舊拍排緊隊，
     *  job 會先熄後著（有快有慢就係咁嚟）。
     *  兼做所有 stop 路徑嘅 choke 點：嘴 shadow 一齊 reset 做 -2（無 TTS
     *  先），否則下首歌有聲嗰陣 target(0)==shadow(0) 永遠唔推，個嘴唔再著。 */
    private void discoPushOff() {
        Runnable job = null;
        synchronized (discoLedLock) {
            discoPendingHead = -2;
            discoPendingEye = -2;
            discoHeadPending = false;
            discoEyePending = false;
            if (!LedCenter.isMouthTtsActive()) {
                discoPendingMouth = -2;
                discoLastMouthSpeed = -2;
            }
            discoMouthQuietSinceMs = 0;
            if (discoLedBusy) return;
            discoLedBusy = true;
            job = discoLedJob;
        }
        if (job != null) {
            try {
                discoLedExecutor.execute(job);
            } catch (Throwable ignore) {
                synchronized (discoLedLock) {
                    discoLedBusy = false;
                }
            }
        }
    }

    /** pause/stop/播完/出錯嗰陣即刻熄 disco 燈——唔等短命燈效自己過期，
     *  個嘴（MAX breathing）更加唔會自己熄。得 disco 開緊先郁手；
     *  閂咗嗰陣啲燈係人哋嘅（音量/TTS/其他），唔好掂。 */
    private void discoPushOffIfEnabled() {
        if (!isDiscoEnabled()) return;
        discoStopsNow();
        discoPushOff();
    }

    /** 即停本體：直接掂驅動，唔經 disco executor 排隊——條 queue 塞住
     *  嗰陣排隊版會慢幾秒，直接版同 stop-all 一樣快（stop-all 都係咁直掂）。
     *  排隊版照跟尾（清舊拍＋影子），冪等多送無害。
     *  open 間中會撞正驅動忙碌而失敗（disco 高頻 hammer 緊嗰陣最常見），
     *  最多補 3 次（隔 50ms）——一次唔得就靜靜放棄，之前咀慢幾秒就係咁嚟。
     *  三次都唔得先 log（logcat 睇到，唔彈用家）。 */
    private void discoStopsNow() {
        for (int attempt = 1; attempt <= 3; attempt++) {
            boolean headOk = false;
            boolean eyeOk = false;
            boolean mouthOk = true;
            try {
                headOk = DirectLedController.stopHead5Mic();
            } catch (Throwable ignore) {
                headOk = false;
            }
            try {
                eyeOk = DirectLedController.stopEye5Mic();
            } catch (Throwable ignore) {
                eyeOk = false;
            }
            if (!LedCenter.isMouthTtsActive()) {
                try {
                    mouthOk = com.ubtechinc.alpha.hardware.MouthLedData.off().apply();
                } catch (Throwable ignore) {
                    mouthOk = false;
                }
            }
            if (headOk && eyeOk && mouthOk) return;
            if (attempt < 3) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        Log.w(TAG, "discoStopsNow: LED stops still failing after 3 attempts (driver busy?)");
    }

    private final Runnable discoLedJob = new Runnable() {
        // pending 值：-1＝無嘢做，-2＝熄燈；頭 VU／眼拍子機／嘴另有 field
        @Override
        public void run() {
            for (;;) {
                int h;
                int e;
                int hc;
                int hp3;
                int hp4;
                boolean hu;
                int ec;
                int ep3;
                int ep4;
                boolean eu;
                int mm;
                boolean sysFlip;
                synchronized (discoLedLock) {
                    h = discoPendingHead;
                    e = discoPendingEye;
                    hc = discoPendingHeadColor;
                    hp3 = discoPendingHeadP3;
                    hp4 = discoPendingHeadP4;
                    hu = discoHeadPending;
                    ec = discoPendingEyeColor;
                    ep3 = discoPendingEyeP3;
                    ep4 = discoPendingEyeP4;
                    eu = discoEyePending;
                    mm = discoPendingMouth;
                    discoPendingHead = -1;
                    discoPendingEye = -1;
                    discoHeadPending = false;
                    discoEyePending = false;
                    discoPendingMouth = -1;
                    // 熄咗 disco 之後先至排到／之前留低嘅嘢，一律丟走唔打
                    // （淨係 -2 熄燈本身行得；嘴就睇下 TTS 播唔播緊）。
                    if (!isDiscoEnabled()) {
                        if (h != -2) h = -1;
                        if (e != -2) e = -1;
                        hu = false;
                        eu = false;
                        if (mm != -2 || LedCenter.isMouthTtsActive()) mm = -1;
                        discoSystemLightsLevel = false;
                    }
                    // 系統燈（pad v-/v+、wifi、胸口 mute）**跟咀**：咀呼吸緊
                    // （mm >= 0）＝有聲 → 一齊著；咀熄（mm == -2：停歌／pause／
                    // 連續靜 3 秒）→ 一齊熄。呢個就係用戶要嘅「有音樂先著燈，
                    // 跟眼/頭/咀一齊著一齊熄」。
                    // 用咀做訊號（電平），唔用每幀有冇頭/眼 op（會每幀閃），
                    // 亦都唔靠 play/stop 事件（會自己行起／pause 漏）。
                    if (mm >= 0) discoSystemLightsLevel = true;
                    else if (mm == -2) discoSystemLightsLevel = false;
                    sysFlip = discoSystemLightsLevel != discoSystemLightsOn;
                    if (h == -1 && e == -1 && !hu && !eu && mm == -1 && !sysFlip) {
                        discoLedBusy = false;
                        return;
                    }
                }
                boolean ok;
                // 一轉齊推：一批過（一次 open），唔逐個開關 fd——快三倍，
                // 中間無黑場，驅動負載都細三倍。衰一步即停，唔 hammer。
                java.util.List<com.ubtechinc.alpha.hardware.DirectLedController.LedOp> ops =
                        new java.util.ArrayList<>(3);
                if (h == -2 || e == -2) {
                    // 熄＝全域 OFF，一個就夠（頭眼一齊清）。OFF 係「一鑊清晒」，
                    // 會連 pad 14/16 同 wifi 12/13 一齊清。
                    // 系統燈跟頭/眼/咀一齊熄，所以呢度**唔補 pad**。
                    // 重要：呢度只可以清「已套用」嗰個 flag，**唔可以**清
                    // discoSystemLightsLevel——因為停歌排嘅 -2 可能仲喺 queue，
                    // 落一首新歌已經 want(true) 咗，仲照清就會將新歌個指示燈熄咗
                    // （實機：播緊歌 pad 唔著）。要熄由 stop/pause 路徑自己 want(false)。
                    boolean wasSysOn = discoSystemLightsOn;
                    discoSystemLightsOn = false;
                    ops.add(com.ubtechinc.alpha.hardware.DirectLedController.LedOp.off());
                    ops.addAll(ledCenter.discoSystemLightsOps(false));
                    if (wasSysOn) ledCenter.discoMuteLed(false);
                }
                if (hu) {
                    ops.add(com.ubtechinc.alpha.hardware.DirectLedController.LedOp.head(
                            hc, DISCO_BRIGHTNESS, hp3, hp4, Integer.MAX_VALUE, 0, DISCO_HEAD_EFFECT_MS, 0));
                }
                if (eu) {
                    ops.add(com.ubtechinc.alpha.hardware.DirectLedController.LedOp.eye(
                            ec, DISCO_BRIGHTNESS, ep3, ep4, Integer.MAX_VALUE, 0, DISCO_EYE_EFFECT_MS, 0));
                }
                if (mm == -2) {
                    ops.add(com.ubtechinc.alpha.hardware.DirectLedController.LedOp.mouth(
                            Integer.MAX_VALUE, 0, 0, Integer.MAX_VALUE, 0));
                } else if (mm >= 0) {
                    ops.add(com.ubtechinc.alpha.hardware.DirectLedController.LedOp.mouth(
                            Integer.MAX_VALUE, mm, 0, Integer.MAX_VALUE, 1));
                }
                // 系統燈（pad v-/v+、wifi 紅、胸口 mute）跟頭/眼/咀**同一個
                // batch、同一個 job** 一齊著一齊熄（用戶要求：唔好分開做）。
                // sysFlip 係電平轉換（discoSystemLightsLevel 由播歌／停歌改），
                // 唔係每幀有冇頭/眼/咀 op——用後者會令 pad 每幀閃。
                if (sysFlip) {
                    discoSystemLightsOn = discoSystemLightsLevel;
                    ops.addAll(ledCenter.discoSystemLightsOps(discoSystemLightsOn));
                    // 胸口 mute 燈行 chest 串口（唔喺 /dev/led_eye batch 入面），
                    // 但時機跟呢個轉變，所以依然係「一齊」。
                    ledCenter.discoMuteLed(discoSystemLightsOn);
                }
                try {
                    ok = ops.isEmpty() || com.ubtechinc.alpha.hardware.DirectLedController.runBatch(ops);
                } catch (Throwable ignore) {
                    ok = false;
                }
                if (ok) {
                    discoFailStreak = 0;
                    discoPushCount++;
                    discoWatchHeartbeat(SystemClock.elapsedRealtime());
                } else {
                    discoFailStreak++;
                    Log.w(TAG, "disco LED failed x" + discoFailStreak);
                    if (discoFailStreak >= DISCO_FAIL_DISABLE_AT) {
                        try {
                            prefs().edit().putBoolean(PREF_DISCO_ENABLED, false).apply();
                        } catch (Throwable ignore) {
                        }
                        Log.e(TAG, "disco auto-disabled after " + discoFailStreak
                                + " consecutive LED failures (driver wedged?)");
                        discoWatchEvent("AUTO-DISABLED fails=" + discoFailStreak);
                    }
                }
            }
        }
    };

    /** Disco 拍點：跑喺 Visualizer callback thread（唔係 main）。開關開先推燈；
     *  眼係左右拍子機（低頻一下左眼行前一格，高頻一下右眼行前一格）。絕不 throw。 */
    private void discoOnSpectrumFrame() {
        try {
            // 低／高／人聲頻段（bins 2026-10 起真 log 均分 40Hz-16k，
            // index 範圍跟住搬，覆蓋頻率同舊版一致：bass ≈40-180Hz、
            // high ≈490Hz+、vocal ≈110Hz-5.9kHz；門檻係量級數，暫唔郁，
            // 實機聽落唔對再調，見下）。
            double bassSum = 0;
            for (int i = 0; i <= 5 && i < MUSIC_SPECTRUM_BANDS; i++) {
                bassSum += musicSpectrumBands[i];
            }
            double bass = bassSum / 6;
            double highSum = 0;
            for (int i = 10; i <= 23 && i < MUSIC_SPECTRUM_BANDS; i++) {
                highSum += musicSpectrumBands[i];
            }
            double high = highSum / 14;
            long now = SystemClock.elapsedRealtime();
            long lastFrame = discoLastFrameAtMs;
            discoLastFrameAtMs = now;
            double decay = 1.0;
            if (lastFrame > 0 && now > lastFrame) {
                long dt = now - lastFrame;
                if (dt > 0 && dt < 10000) {
                    decay = Math.pow(0.5, (double) dt / DISCO_PEAK_HALFLIFE_MS);
                }
            }
            double bassRecent = Math.max(bass, discoBassRecentMax * decay);
            double highRecent = Math.max(high, discoHighRecentMax * decay);
            discoBassRecentMax = bassRecent;
            discoHighRecentMax = highRecent;
            double vocalSum = 0;
            for (int i = 4; i <= 19 && i < MUSIC_SPECTRUM_BANDS; i++) {
                vocalSum += musicSpectrumBands[i];
            }
            double vocal = vocalSum / 16;
            double vocalPrev = discoVocalPrev;
            discoVocalPrev = vocal;
            double vocalRecent = Math.max(vocal, discoVocalRecentMax * decay);
            discoVocalRecentMax = vocalRecent;
            if (!isDiscoEnabled()) return;
            // pause 緊唔推（見 discoPauseHold）：尾音幀唔好再點燈。
            if (discoPauseHold) return;
            // 頭：假立體聲 VU（左＝低頻粒數，右＝高頻粒數；變先推，靜音即 0/0 熄）
            int left = vuCount(bass, bassRecent);
            int right = vuCount(high, highRecent);
            boolean vuChanged = left != discoLastVuLeft || right != discoLastVuRight;
            // 眼跟人聲：人聲頻段有存在感先閃——存在期間約 100ms 轉一次，
            // 樂句起頭（爆發）即閃，唔使等；1-7 純隨機
            boolean vocalPresent = vocal >= Math.max(DISCO_VOCAL_FLOOR, vocalRecent * DISCO_VOCAL_PRESENCE_RATIO);
            boolean vocalAttack = vocal - vocalPrev >= Math.max(DISCO_ONSET_MIN, vocalRecent * DISCO_ONSET_RATIO);
            boolean eyeFire = vocalPresent
                    && (vocalAttack || now - discoEyeLedAtMs >= DISCO_EYE_CADENCE_MS);
            // 分開推出：眼 100ms 閘，頭 VU 100ms 閘（唔好 hammer 驅動）
            if (vuChanged && now - discoLastVuPushAtMs >= DISCO_VU_INTERVAL_MS) {
                discoLastVuPushAtMs = now;
                discoLastVuLeft = left;
                discoLastVuRight = right;
                discoPushHeadVu(left, right);
            }
            if (eyeFire && now - discoLastPushAtMs >= DISCO_PUSH_INTERVAL_MS) {
                discoLastPushAtMs = now;
                discoEyeLedAtMs = now;
                discoPushEyes(1 + discoRandom.nextInt(7), 255, 255);
            }
            // 嘴：每幀計一次，有聲即最快呼吸（speed 0，同 TTS 一樣），
            // 變先推（唔係每幀 hammer 驅動）；連續靜音 3 秒先真熄
            // （唔好畀間奏／細聲位 chok 熄）；TTS 播緊嗰陣讓路唔郁（佢把聲要個嘴）
            if (!LedCenter.isMouthTtsActive()) {
                double all = 0;
                for (int i = 0; i < MUSIC_SPECTRUM_BANDS; i++) all += musicSpectrumBands[i];
                all /= MUSIC_SPECTRUM_BANDS;
                if (all < DISCO_SILENCE_MIN) {
                    if (discoMouthQuietSinceMs == 0) discoMouthQuietSinceMs = now;
                    if (now - discoMouthQuietSinceMs >= 3000 && discoLastMouthSpeed != -2) {
                        discoLastMouthSpeed = -2;
                        discoPushMouth(-2);
                    }
                } else {
                    discoMouthQuietSinceMs = 0;
                    if (discoLastMouthSpeed != 0) {
                        discoLastMouthSpeed = 0;
                        discoPushMouth(0);
                    }
                }
            }
        } catch (Throwable ignore) {
        }
    }

    /** 用 log 刻度起「band index -> FFT bin 範圍」對照表, 範圍 40Hz - 16kHz
     *  （bins log 均分，每格等闊；舊版 frac 誤寫 (b/24)^2，低頻塞咗 7 格喺
     *  60Hz 以下，顯示＋disco 低頻解像全歪，2026-10 改返真 log）。
     *  上限 16k（唔係 Nyquist）係為咗包埋 EQ 最高 band（14kHz）；取樣率低過
     *  32k 嗰陣自動㩒返 Nyquist，有幾多用幾多。 */
    private void buildMusicSpectrumBinMap(int samplingRate, int binCount) {
        if (samplingRate <= 0 || binCount <= 0) return;
        double minFreq = 40.0;
        double maxFreq = Math.min(16000.0, samplingRate / 2.0);
        musicSpectrumBinMap = new int[MUSIC_SPECTRUM_BANDS + 1];
        for (int b = 0; b <= MUSIC_SPECTRUM_BANDS; b++) {
            double frac = (double) b / MUSIC_SPECTRUM_BANDS; // 真 log 均分
            double freq = minFreq * Math.pow(maxFreq / minFreq, frac);
            int bin = (int) Math.round(freq / samplingRate * binCount * 2.0);
            musicSpectrumBinMap[b] = Math.max(0, Math.min(binCount - 1, bin));
        }
        // 保證單調遞增, 避免某些 band 沒有 bin 可用。
        for (int b = 1; b <= MUSIC_SPECTRUM_BANDS; b++) {
            if (musicSpectrumBinMap[b] <= musicSpectrumBinMap[b - 1]) {
                musicSpectrumBinMap[b] = musicSpectrumBinMap[b - 1] + 1;
            }
        }
    }

    private void setupMusicVisualizerLocked(android.media.MediaPlayer mp) {
        releaseMusicVisualizerLocked();
            releaseMusicEqualizerLocked();
        try {
            android.media.audiofx.Visualizer v =
                    new android.media.audiofx.Visualizer(mp.getAudioSessionId());
            int[] range = android.media.audiofx.Visualizer.getCaptureSizeRange();
            v.setCaptureSize(range != null ? range[1] : 1024);
            v.setDataCaptureListener(
                    new android.media.audiofx.Visualizer.OnDataCaptureListener() {
                        @Override
                        public void onWaveFormDataCapture(
                                android.media.audiofx.Visualizer visualizer,
                                byte[] waveform, int samplingRate) {
                            // 不需要 waveform, 只要 FFT。
                        }

                        @Override
                        public void onFftDataCapture(
                                android.media.audiofx.Visualizer visualizer,
                                byte[] fft, int samplingRate) {
                            updateMusicSpectrumFromFft(fft, samplingRate);
                        }
                    },
                    // 全速（約 20Hz／50ms）：愛情蝙蝠俠係鼓機，平均 200ms 一下 kick，
                    // 半速（10Hz）會 alias 到半拍兼相位亂跳，睇落就係跟唔準。
                    android.media.audiofx.Visualizer.getMaxCaptureRate(),
                    false /* waveform */, true /* fft */);
            v.setEnabled(true);
            musicVisualizer = v;
        } catch (Throwable t) {
            // Visualizer 這個 effect 一樣不保證每台機器都有 - 沒有就沒有 spectrum 顯示,
            // 不要因此拖累整首歌播不了。
            Log.w(TAG, "Visualizer unavailable on this device", t);
            musicVisualizer = null;
        }
    }

    private void releaseMusicVisualizerLocked() {
        if (musicVisualizer != null) {
            try {
                musicVisualizer.setEnabled(false);
                musicVisualizer.release();
            } catch (Exception ignored) {
            }
            musicVisualizer = null;
        }
        java.util.Arrays.fill(musicSpectrumBands, 0);
    }

    // -- Music Equalizer --------------------------------------
    // android.media.audiofx.Equalizer 綁 currentMusicPlayer／currentRadioPlayer
    // 的 audio session，生命週期同 Visualizer 完全同步（上面 2 處 setup、
    // 6 處 release 已勾，本地＋電台共用同一套）。
    // 預設關（flat 無驚喜）；開關＋preset＋自定 levels 經 prefs 持久化，
    // 下首歌／切本地↔電台自動重套。部機 band 數唔假設係 5（preset 表經
    // MusicEq resample；單測見 MusicEqTest）。
    private static final String PREF_EQ_ENABLED = "music_eq_enabled";
    private static final String PREF_EQ_PRESET = "music_eq_preset";
    private static final String PREF_EQ_LEVELS = "music_eq_levels"; // 自定 mB csv
    private volatile android.media.audiofx.Equalizer musicEqualizer;
    /** latch：setup 證實過部機無 EQ 就以後都報 unsupported，唔使每首歌試一次。 */
    private volatile boolean eqUnsupported = false;

    private boolean isEqEnabled() {
        try {
            // 預設開（用戶定案：無開關掣，一開就係標準 preset；要閂經 API）。
            return prefs().getBoolean(PREF_EQ_ENABLED, true);
        } catch (Throwable ignore) {
            return true;
        }
    }

    private String eqPreset() {
        try {
            String p = prefs().getString(PREF_EQ_PRESET, MusicEq.NORMAL);
            return MusicEq.isPreset(p) ? p : MusicEq.NORMAL;
        } catch (Throwable ignore) {
            return MusicEq.NORMAL;
        }
    }

    private void setupMusicEqualizerLocked(android.media.MediaPlayer mp) {
        releaseMusicEqualizerLocked();
        if (eqUnsupported || mp == null) return;
        try {
            android.media.audiofx.Equalizer eq =
                    new android.media.audiofx.Equalizer(0, mp.getAudioSessionId());
            applyEqSettingsLocked(eq);
            eq.setEnabled(isEqEnabled());
            musicEqualizer = eq;
        } catch (Throwable t) {
            // 同 Visualizer 一樣：effect 唔保證每台機都有，無就無 EQ，唔好拖累播歌。
            Log.w(TAG, "Equalizer unavailable on this device", t);
            musicEqualizer = null;
            eqUnsupported = true;
        }
    }

    private void releaseMusicEqualizerLocked() {
        if (musicEqualizer != null) {
            try {
                musicEqualizer.setEnabled(false);
                musicEqualizer.release();
            } catch (Exception ignored) {
            }
            musicEqualizer = null;
        }
    }

    /** 按 prefs（preset／custom levels）寫入全部 bands，逐 band clamp 落 device range。 */
    private void applyEqSettingsLocked(android.media.audiofx.Equalizer eq) {
        short nBands = eq.getNumberOfBands();
        int[] mb = resolveEqLevelsMb(nBands);
        for (short b = 0; b < nBands; b++) {
            short[] range = eq.getBandLevelRange(); // {min,max} mB
            eq.setBandLevel(b, (short) MusicEq.clampMb(mb[b], range[0], range[1]));
        }
    }

    private int[] resolveEqLevelsMb(short nBands) {
        String preset = eqPreset();
        if (MusicEq.CUSTOM.equals(preset)) {
            try {
                String csv = prefs().getString(PREF_EQ_LEVELS, "");
                return MusicEq.parseLevelsMb(csv, nBands, nBands);
            } catch (Throwable ignore) {
                // 自定值壞／數目唔啱（換過機／band 數變）即跌落 normal，唔好唔出聲。
            }
        }
        int[] db = MusicEq.presetDb(preset);
        if (db == null) db = MusicEq.presetDb(MusicEq.NORMAL);
        int[] rs = MusicEq.resampleDb(db, nBands);
        int[] out = new int[nBands];
        for (int i = 0; i < nBands; i++) out[i] = MusicEq.dbToMb(rs[i]);
        return out;
    }

    /** EQ caps：一格（band 數／中心頻率 mHz／每 band mB 範圍）。 */
    private static final class EqCaps {
        short bands;
        int[] freqMHz;
        short[] minMb;
        short[] maxMb;
    }

    private static EqCaps readEqCaps(android.media.audiofx.Equalizer eq) {
        EqCaps c = new EqCaps();
        c.bands = eq.getNumberOfBands();
        c.freqMHz = new int[c.bands];
        c.minMb = new short[c.bands];
        c.maxMb = new short[c.bands];
        for (short b = 0; b < c.bands; b++) {
            c.freqMHz[b] = eq.getCenterFreq(b);
            short[] range = eq.getBandLevelRange();
            c.minMb[b] = range[0];
            c.maxMb[b] = range[1];
        }
        return c;
    }

    private EqCaps liveEqCaps() {
        android.media.audiofx.Equalizer eq = musicEqualizer;
        if (eq == null) return null;
        try {
            return readEqCaps(eq);
        } catch (Throwable ignore) {
            return null;
        }
    }

    /** 未播緊歌都問到 caps：session 0＝global mix，問完即放，唔 enable 唔影響聲。 */
    private EqCaps probeEqCaps() {
        android.media.audiofx.Equalizer eq = null;
        try {
            eq = new android.media.audiofx.Equalizer(0, 0);
            return readEqCaps(eq);
        } catch (Throwable ignore) {
            return null;
        } finally {
            if (eq != null) {
                try { eq.release(); } catch (Exception ignored) {}
            }
        }
    }

    private int[] liveEqLevels(EqCaps caps) {
        android.media.audiofx.Equalizer eq = musicEqualizer;
        if (eq == null || caps == null) return null;
        try {
            int[] out = new int[caps.bands];
            for (short b = 0; b < caps.bands; b++) out[b] = eq.getBandLevel(b);
            return out;
        } catch (Throwable ignore) {
            return null;
        }
    }

    private String eqJson(EqCaps caps, int[] levels, Boolean applied) {
        StringBuilder sb = new StringBuilder("{\"ok\":true,");
        sb.append("\"supported\":").append(!eqUnsupported).append(",");
        sb.append("\"bandsKnown\":").append(caps != null).append(",");
        sb.append("\"enabled\":").append(isEqEnabled()).append(",");
        sb.append("\"preset\":\"").append(MainActivity.jsonSafe(eqPreset())).append("\",");
        sb.append("\"bands\":[");
        if (caps != null) {
            for (int b = 0; b < caps.bands; b++) {
                if (b > 0) sb.append(",");
                sb.append("{\"band\":").append(b)
                        .append(",\"freqHz\":").append(caps.freqMHz[b] / 1000)
                        .append(",\"minMb\":").append(caps.minMb[b])
                        .append(",\"maxMb\":").append(caps.maxMb[b])
                        .append(",\"levelMb\":").append(levels != null && b < levels.length ? levels[b] : 0)
                        .append("}");
            }
        }
        sb.append("],");
        String customCsv = "";
        try { customCsv = prefs().getString(PREF_EQ_LEVELS, ""); } catch (Throwable ignored) {}
        if (customCsv == null) customCsv = "";
        sb.append("\"customMb\":\"").append(MainActivity.jsonSafe(customCsv)).append("\"");
        if (applied != null) sb.append(",\"applied\":").append(applied);
        sb.append("}");
        return sb.toString();
    }

    public HttpServer.ApiResponse musicEqGet() {
        EqCaps caps = liveEqCaps();
        if (caps == null) caps = probeEqCaps();
        int[] levels = liveEqLevels(caps);
        if (levels == null && caps != null) {
            try { levels = resolveEqLevelsMb(caps.bands); } catch (Throwable ignore) { levels = null; }
        }
        return HttpServer.ApiResponse.ok(eqJson(caps, levels, null));
    }

    public HttpServer.ApiResponse musicEqSet(Map<String, String> query) {
        boolean enabled = ApiValidator.optionalBoolean(query, "enabled", isEqEnabled());
        String preset = eqPreset();
        String presetParam = query != null ? query.get("preset") : null;
        if (presetParam != null && !presetParam.isEmpty()) {
            presetParam = presetParam.trim().toLowerCase(java.util.Locale.US);
            if (!MusicEq.isPreset(presetParam)) {
                throw new IllegalArgumentException("parameter 'preset' must be one of [normal,classical,dance,rock,jazz,pop,bass,treble,custom], got: " + presetParam);
            }
            preset = presetParam;
        }
        String levelsCsv = null;
        String levelsParam = query != null ? query.get("levels") : null;
        if (levelsParam != null && !levelsParam.isEmpty()) {
            int[] lv = MusicEq.parseLevelsMb(levelsParam.trim(), 1, 16);
            // live band 數已知即驗數目（播緊先驗到；未播就照存，下首套嗰陣先 clamp／跌落）。
            EqCaps caps = liveEqCaps();
            if (caps != null && lv.length != caps.bands) {
                throw new IllegalArgumentException("parameter 'levels' must have " + caps.bands
                        + " values on this device, got: " + lv.length);
            }
            levelsCsv = levelsParam.trim();
            preset = MusicEq.CUSTOM; // 推過桿即轉 custom（同一般 EQ app 一致）。
        }
        prefs().edit().putBoolean(PREF_EQ_ENABLED, enabled).apply();
        prefs().edit().putString(PREF_EQ_PRESET, preset).apply();
        if (levelsCsv != null) prefs().edit().putString(PREF_EQ_LEVELS, levelsCsv).apply();
        // 播緊即時套（未播就下首 setup 自動套，唔使等）。
        boolean applied = false;
        android.media.audiofx.Equalizer eq = musicEqualizer;
        if (eq != null) {
            try {
                applyEqSettingsLocked(eq);
                eq.setEnabled(enabled);
                applied = true;
            } catch (Throwable t) {
                Log.w(TAG, "musicEqSet apply failed", t);
            }
        }
        EqCaps caps = liveEqCaps();
        if (caps == null) caps = probeEqCaps();
        int[] levels = liveEqLevels(caps);
        if (levels == null && caps != null) {
            try { levels = resolveEqLevelsMb(caps.bands); } catch (Throwable ignore) { levels = null; }
        }
        return HttpServer.ApiResponse.ok(eqJson(caps, levels, applied));
    }

    /** Lists every playable audio file directly inside LOCAL_MUSIC_DIR (non-recursive -
     *  keeps this predictable for a small hand-managed folder rather than silently
     *  picking up files buried in sub-folders). Filters by extension only (see
     *  LOCAL_MUSIC_EXTENSIONS) since there's no MediaStore index guaranteed for a
     *  manually-copied folder on API 22. Returns an empty list (never null) if the
     *  folder doesn't exist or isn't readable - callers must treat that as a normal
     *  "no music" case, not a bug. Sorted by filename for a stable, predictable order
     *  across calls (directory listing order is otherwise filesystem-dependent). */
    public java.util.List<java.io.File> listLocalMusicFiles() {
        java.util.List<java.io.File> result = new java.util.ArrayList<>();
        java.io.File[] files = LOCAL_MUSIC_DIR.listFiles();
        if (files == null) return result;
        for (java.io.File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            int dot = name.lastIndexOf('.');
            if (dot < 0 || dot == name.length() - 1) continue;
            String ext = name.substring(dot + 1).toLowerCase(java.util.Locale.US);
            if (LOCAL_MUSIC_EXTENSIONS.contains(ext)) result.add(f);
        }
        java.util.Collections.sort(result, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        return result;
    }

    /** Resolves a human-supplied song name/query to an actual file in LOCAL_MUSIC_DIR -
     *  mirrors resolveActionId()'s three-tier match (exact filename incl. extension,
     *  then exact match against the filename without extension, then substring either
     *  direction) so the XiaoZhi LLM can just say a song's (approximate) name instead
     *  of needing to know the exact on-disk filename/extension. Returns null if nothing
     *  matches closely enough, same "don't guess" philosophy as resolveActionId(). */
    public java.io.File resolveLocalMusicFile(String query) {
        java.util.List<java.io.File> files = listLocalMusicFiles();
        String q = query == null ? "" : query.trim();
        if (q.isEmpty() || files.isEmpty()) return null;

        for (java.io.File f : files) {
            if (q.equals(f.getName())) return f;
        }
        String qLower = q.toLowerCase(java.util.Locale.US);
        for (java.io.File f : files) {
            String base = stripExtension(f.getName());
            if (qLower.equals(base.toLowerCase(java.util.Locale.US))) return f;
        }
        for (java.io.File f : files) {
            String baseLower = stripExtension(f.getName()).toLowerCase(java.util.Locale.US);
            if (baseLower.contains(qLower) || qLower.contains(baseLower)) return f;
        }
        return null;
    }

    private static String stripExtension(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot < 0 ? filename : filename.substring(0, dot);
    }

    /** 本地播歌時 random 動作不停動直到播完：固定間隔重複觸發
     *  triggerRandomFillerAction()。
     *  用固定間隔 (而不是「等動作做完再動下一個」) 的原因是: AIDL 沒有提供任何
     *  查詢「一個 action 什麼時候做完」的方法 (見 AIDL_REFERENCE.md, action_PlayActionName
     *  只是 fire-and-forget), 沒辦法準確知道上一個動作多久才做完, 所以選一個
     *  保守的固定 cadence, 對絕大部分動作長度來說都足夠做完那個動作再開始
     *  下一個, 不會不斷打斷上一個尚未做完的動作。 */
    private static final long MUSIC_FILLER_ACTION_INTERVAL_MS = 3500;

    /** 目前正在執行的「播歌隨機動作」循環 Runnable, null = 沒有在執行 - 用來讓
     *  stopLocalMusicPlaybackLocked() 用 mainHandler.removeCallbacks() 準確停止
     *  這個循環, 不用靠猜。 */
    private Runnable musicFillerActionLoop;

    /** 播歌隨機動作開關 - 讀取 SharedPreferences, 預設 true。每個 loop tick 都即時讀取，
     *  用戶隨時喺 UI 切換，唔使重播。映射事件共用讀態（public 純讀，寫經
     *  fillerActionSet／toggleFillerAction）。 */
    public boolean isMusicFillerActionEnabled() {
        return prefs().getBoolean(PREF_MUSIC_FILLER_ACTION_ENABLED, true);
    }

    /** 啟動「播歌期間不斷動隨機動作」的循環 - 每 MUSIC_FILLER_ACTION_INTERVAL_MS 觸發一次，
     *  再重新 schedule 自己，直到 boundPlayer 不再是 currentMusicPlayer（播完／被停／被取代）
     *  或用戶暫停。用 mainHandler.postDelayed 排程，唔會阻塞主線程；真正動作播放喺獨立 thread。 */
    private void startMusicFillerActionLoop(final android.media.MediaPlayer boundPlayer) {
        Runnable loop = new Runnable() {
            @Override
            public void run() {
                synchronized (AudioCenter.this) {
                    if (currentMusicPlayer != boundPlayer || localMusicPaused) {
                        // 整首歌已經播完/被叫停/被第二首歌取代了，或者用戶按了暫停 -
                        // 這個循環對應的播放已經不再有效（暫停由 resume 重啟新循環，
                        // 見 localMusicResume），不再重新 schedule，自然結束。
                        return;
                    }
                }
                // 開關 - 用戶隨時可以在音樂 tab 切換「random 動作」
                // 這個開關, 每次 tick 都即時讀取最新值, 不用等下一次播歌才生效。
                // 關閉時只是跳過「動一下」這個動作, loop 本身仍然繼續 schedule
                // 下去 (讓用戶隨時開啟都能立即恢復, 不用 stop/replay 那首歌)。
                if (isMusicFillerActionEnabled()) {
                    triggerMusicFillerAction();
                }
                synchronized (AudioCenter.this) {
                    if (currentMusicPlayer == boundPlayer && musicFillerActionLoop != null) {
                        mainHandler.postDelayed(musicFillerActionLoop, MUSIC_FILLER_ACTION_INTERVAL_MS);
                    }
                }
            }
        };
        musicFillerActionLoop = loop;
        mainHandler.postDelayed(loop, MUSIC_FILLER_ACTION_INTERVAL_MS);
    }

    /** 停止 startMusicFillerActionLoop() 開始的循環 (如果有的話) - 供
     *  stopLocalMusicPlaybackLocked()/localMusicPause() 呼叫, 也供 onCompletion/onError
     *  這兩個 listener 呼叫 (整首歌自然播完/播壞都應該立即停止動作, 不用等到下一次
     *  loop tick 才發現 currentMusicPlayer 已經不對才罷手)。
     *  淨停本地循環，共用循環由呼叫方按電台狀態決定（stop 時經 stopSharedFillerLoopIfIdle，
     *  pause 時電台播緊要留返共用循環畀電台）。 */
    private void stopMusicFillerActionLoop() {
        if (musicFillerActionLoop != null) {
            mainHandler.removeCallbacks(musicFillerActionLoop);
            musicFillerActionLoop = null;
        }
    }

    // 共用隨機動作循環 — 本地與電台共用同一開關與同一節奏，兩者任一在播即觸發。
    // 本地暫停（localMusicPaused）不算「在播」：淨係本地播緊（無暫停）或電台播緊先觸發，
    // 否則自然結束（resume 會重啟，見 localMusicResume）。
    private Runnable sharedFillerLoop;
    private synchronized void startSharedFillerLoop() {
        if (sharedFillerLoop != null) return;
        final Runnable loop = new Runnable() {
            @Override
            public void run() {
                boolean hasActivePlayer = false;
                boolean radioActive = false;
                synchronized (AudioCenter.this) {
                    radioActive = currentRadioPlayer != null;
                    if ((currentMusicPlayer != null && !localMusicPaused) || radioActive) hasActivePlayer = true;
                }
                if (hasActivePlayer && isMusicFillerActionEnabled()) {
                    // 淨本地在播先用可取消版（pause 同 tick 撞車都唔會播）；
                    // 電台有份在播就沿用原本行為（電台無暫停概念）。
                    if (!radioActive) triggerMusicFillerAction();
                    else triggerRandomFillerAction();
                }
                synchronized (AudioCenter.this) {
                    // 用 this 而非 loop 變數，避免「variable loop might not have been initialized」編譯錯誤
                    if (sharedFillerLoop == this && hasActivePlayer) {
                        mainHandler.postDelayed(this, MUSIC_FILLER_ACTION_INTERVAL_MS);
                    } else {
                        sharedFillerLoop = null;
                    }
                }
            }
        };
        sharedFillerLoop = loop;
        mainHandler.postDelayed(loop, MUSIC_FILLER_ACTION_INTERVAL_MS);
    }
    private synchronized void stopSharedFillerLoop() {
        if (sharedFillerLoop != null) {
            mainHandler.removeCallbacks(sharedFillerLoop);
            sharedFillerLoop = null;
        }
    }
    private synchronized void stopSharedFillerLoopIfIdle() {
        if (currentMusicPlayer == null && currentRadioPlayer == null) {
            stopSharedFillerLoop();
        }
    }

    /** onDestroy 共用：停播（上面 MainActivity 會調）、拆 watch loop、
     *  停 disco 線程、放共用頻譜。之前 executor／watch loop／Visualizer
     *  無人收，process 唔死嗰陣一直漏（特別係 disco executor 條 thread）。 */
    public synchronized void shutdown() {
        stopLocalMusicPlaybackLocked();
        stopRadioPlaybackLocked();
        try {
            mainHandler.removeCallbacks(discoWatchLoop);
        } catch (Throwable ignore) {
        }
        try {
            discoLedExecutor.shutdownNow();
        } catch (Throwable ignore) {
        }
        try {
            releaseMusicVisualizerLocked();
            releaseMusicEqualizerLocked();
        } catch (Throwable ignore) {
        }
        currentMusicPlayer = null;
        currentRadioPlayer = null;
        currentMusicTrackName = null;
        currentMusicSource = null;
        currentYouTubeVideoId = null;
        currentYouTubeDurationMs = 0;
        currentRadioStationId = null;
        currentRadioStationName = null;
    }

    /** Plays a local music file - same STREAM_MUSIC/prepareAsync()/auto-release shape as
     *  playRingtoneUri(), kept separate so a change to one playback path can't affect the other.
     *  Stops whatever local music track was previously playing first.
     *
     *  隨機動作循環喺 onPrepared（真正 start() 之後）先啟動，而唔係 prepareAsync() 一發出就做：
     *  播唔到嘅檔案（損壞）唔應該先郁咗動作，「動作」要同「真係有歌聲」同步。 */
    public synchronized void playLocalMusicFile(java.io.File file) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return; // 低電量鎖
        localMusicPaused = false; // 新歌：上首 pause 嘅旗即清，循環照起
        discoPauseHold = false; // 新歌：上首 pause 嘅 hold 即清，幀到即推
        stopLocalMusicPlaybackLocked();
        // 共用播放器：播本地時停掉電台，避免兩路同時出聲；動作配樂亦停，免疊聲
        stopRadioPlaybackLocked();
        ubxPlayer.stopVoice();
        if (file == null || !file.exists()) {
            return;
        }
        currentMusicSource = "local";
        currentYouTubeVideoId = null;
        currentYouTubeDurationMs = 0;
        android.media.MediaPlayer player = null;
        try {
            player = new android.media.MediaPlayer();
            player.setAudioStreamType(AudioManager.STREAM_MUSIC);
            player.setDataSource(file.getAbsolutePath());
            player.setOnPreparedListener(mp -> {
                // 主線程回調：要同 stop／release（工作線程持鎖）互斥，否則可能對一部剛被
                // release 嘅 player 起 Visualizer／Equalizer 而漏咗（*Locked helper 本身要求持鎖）。
                synchronized (AudioCenter.this) {
                    if (currentMusicPlayer != mp) return; // 已被停止／取代
                    preparedMusicPlayer = mp;
                    mp.start();
                    setupMusicVisualizerLocked(mp);
                    setupMusicEqualizerLocked(mp);
                    startMusicFillerActionLoop(mp);
                    startSharedFillerLoop();
                }
            });
            player.setOnCompletionListener(mp -> {
                synchronized (AudioCenter.this) {
                    releaseDoneMusicPlayerLocked(mp);
                }
            });
            player.setOnErrorListener((mp, what, extra) -> {
                synchronized (AudioCenter.this) {
                    releaseDoneMusicPlayerLocked(mp);
                }
                return true;
            });
            currentMusicPlayer = player;
            currentMusicTrackName = file.getName();
            player.prepareAsync();
        } catch (Exception e) {
            Log.w(TAG, "Failed to play local music file " + file, e);
            // 起唔到嗰部 player 要即 release——唔係會漏一個 MediaPlayer
            // 同佢個 audio session（Visualizer 綁錯 session 會靜晒）。
            // 注意：呢度唔郁 currentMusicPlayer（佢仲係舊嗰部/null），
            // 只放咗呢部新起唔到嘅。
            if (player != null) {
                try {
                    player.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 播放 YouTube Music 解析出嚟的 loopback proxy URL（見 YouTubeMusicController）。
     * 刻意重用 currentMusicPlayer，而唔係另開一個 player：音樂 tab 的
     * status／seek／pause／resume／spectrum／EQ／隨機動作全部照用同一套。
     * 返回 true = prepareAsync 已發出；false = URL 空或 MediaPlayer 起唔到。
     */
    public synchronized boolean playYouTubeStream(String url, String title, String videoId) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return false; // 低電量鎖
        return playYouTubeStream(url, title, videoId, 0);
    }

    /** @param durationSeconds resolve 時攞到嘅歌長（秒，0＝未知），用嚟校正 FFmpeg player 偏短嘅 getDuration()。 */
    public synchronized boolean playYouTubeStream(String url, String title, String videoId,
            int durationSeconds) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return false; // 低電量鎖
        lastMusicError = null;
        lastMusicErrorVideoId = null;
        localMusicPaused = false;
        discoPauseHold = false;
        stopLocalMusicPlaybackLocked();
        stopRadioPlaybackLocked();
        ubxPlayer.stopVoice();
        if (url == null || url.isEmpty()) return false;

        android.media.MediaPlayer player = null;
        try {
            player = new android.media.MediaPlayer();
            player.setAudioStreamType(AudioManager.STREAM_MUSIC);
            if (url.startsWith("http")) NetLog.out("youtube-play", url); // 本機檔案路徑唔係網絡請求
            final long prepareStartMs = System.currentTimeMillis();
            player.setDataSource(url);
            player.setOnPreparedListener(mp -> {
                synchronized (AudioCenter.this) {
                    if (currentMusicPlayer != mp) return;
                    Log.i(TAG, "YouTube stream prepared in "
                            + (System.currentTimeMillis() - prepareStartMs) + "ms");
                    preparedMusicPlayer = mp;
                    mp.start();
                    setupMusicVisualizerLocked(mp);
                    setupMusicEqualizerLocked(mp);
                    startMusicFillerActionLoop(mp);
                    startSharedFillerLoop();
                }
            });
            player.setOnCompletionListener(mp -> {
                synchronized (AudioCenter.this) {
                    releaseDoneMusicPlayerLocked(mp);
                }
            });
            player.setOnErrorListener((mp, what, extra) -> {
                Log.w(TAG, "YouTube stream playback error: what=" + what + " extra=" + extra
                        + " url=" + url);
                synchronized (AudioCenter.this) {
                    // 只記「而家播緊嗰部」嘅錯：舊 player 嘅遲來 callback 唔可以賴到新歌頭上。
                    if (currentMusicPlayer == mp) {
                        lastMusicError = "MediaPlayer error (what=" + what + ", extra=" + extra + ")";
                        lastMusicErrorVideoId = videoId;
                    }
                    releaseDoneMusicPlayerLocked(mp);
                }
                return true;
            });
            currentMusicPlayer = player;
            currentMusicTrackName = (title == null || title.isEmpty()) ? videoId : title;
            currentMusicSource = "youtube";
            currentYouTubeVideoId = videoId;
            currentYouTubeDurationMs = durationSeconds > 0 ? durationSeconds * 1000 : 0;
            player.prepareAsync();
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Failed to play YouTube stream " + url, e);
            if (player != null) {
                try {
                    player.release();
                } catch (Throwable ignored) {
                }
            }
            if (currentMusicPlayer == player) {
                currentMusicPlayer = null;
                currentMusicTrackName = null;
                currentMusicSource = null;
                currentYouTubeVideoId = null;
                currentYouTubeDurationMs = 0;
            }
            return false;
        }
    }

    public synchronized void stopLocalMusicPlayback() {
        musicStopSeq++;
        stopLocalMusicPlaybackLocked();
    }

    private void stopLocalMusicPlaybackLocked() {
        localMusicPaused = false; // stop 即乾淨狀態，下首歌由頭嚟過
        stopMusicFillerActionLoop();
        stopSharedFillerLoopIfIdle();
        discoPushOffIfEnabled();
        // 共用頻譜：若電台仍在播，保留給電台
        if (currentRadioPlayer == null) {
            releaseMusicVisualizerLocked();
            releaseMusicEqualizerLocked();
        }
        if (currentMusicPlayer != null) {
            MediaPlayerUtil.stopRelease(currentMusicPlayer);
            currentMusicPlayer = null;
        }
        preparedMusicPlayer = null;
        currentMusicTrackName = null;
        currentMusicSource = null;
        currentYouTubeVideoId = null;
        currentYouTubeDurationMs = 0;
    }

    /** 本地音樂 OnCompletion/OnError 共用：停 filler loop、（電台沒有播先）放共用
     *  頻譜、release 那部 player、是 current 先清掉（之前兩個 listener 內逐字一樣）。 */
    private void releaseDoneMusicPlayerLocked(android.media.MediaPlayer mp) {
        localMusicPaused = false; // 自然播完／出錯：唔係暫停，唔留旗
        stopMusicFillerActionLoop();
        stopSharedFillerLoopIfIdle();
        discoPushOffIfEnabled();
        // 播完／出錯：如果係「而家播緊嗰部」先熄指示燈。舊 player 嘅 callback
        // 唔可以熄咗新歌嘅燈。
        
        // 若電台仍在播，保留共用頻譜給電台
        if (currentRadioPlayer == null) {
            releaseMusicVisualizerLocked();
            releaseMusicEqualizerLocked();
        }
        mp.release();
        if (preparedMusicPlayer == mp) preparedMusicPlayer = null;
        if (currentMusicPlayer == mp) {
            currentMusicPlayer = null;
            currentMusicTrackName = null;
            currentMusicSource = null;
            currentYouTubeVideoId = null;
            currentYouTubeDurationMs = 0;
        }
    }

    // FM/網路電台播放 (經由 Radio Browser API, radio-browser.info,
    // 動態搜尋全世界公開電台 - 見 searchRadioStations()/resolveRadioStation() 的
    // javadoc) - 獨立一個 field/一套 method, 不和 currentMusicPlayer (本地檔案)
    // 共用, 理由和 currentMusicPlayer 不和 currentRingtonePlayer 共用一樣: 三種播放
    // 應該可以互不影響地各自播放/停止 (例如轉台時不應該連帶讓本地音樂也要停)。和
    // 本地音樂/鈴聲最大的差別: 這裡的 data source 是網路 URL, prepareAsync() 依賴
    // 網路連線, 比本地檔案更容易因為網路問題觸發 onError - 這是
    // playRadioStream() 特意保留 onErrorListener 做事 (清除 currentRadioPlayer)
    // 的原因, 讓下一次「轉台」不會撞到一個已經失效但沒清掉的 reference。
    private android.media.MediaPlayer currentRadioPlayer;

    /** 目前正在播放的電台 Radio Browser stationuuid, null = 沒有播放 - 純粹提供給
     *  audio/radio/status 這個 HTTP endpoint 顯示用, 不影響播放邏輯本身。 */
    private volatile String currentRadioStationId;

    /** 目前正在播放的電台名 (Radio Browser 的 "name") - 和 currentRadioStationId 一起
     *  存, 純粹提供給 audio/radio/status 直接顯示用, 不用為了取得名稱再打一次 API。 */
    private volatile String currentRadioStationName;
    /** 上次播過的電台（停咗都留低，radio_toggle 重播用；每次成功開播即覆蓋）。 */
    private volatile org.json.JSONObject lastRadioStation;

    /** 播放一個電台的直播串流 - 和 playLocalMusicFile()/playRingtoneUri() 一樣的
     *  STREAM_MUSIC/prepareAsync()/auto-release 形狀, 但這裡 setDataSource() 收的
     *  是網路 URL (Radio Browser struct 的 "url_resolved" - 官方文件建議使用這個
     *  而不是 "url": url_resolved 已經解析過 playlist/HTTP redirect, 不需要這台機器自己
     *  再會解析 .pls/.m3u, 對一個沒有 yt-dlp 這類工具的 Android 5.1 App 來說很關鍵),
     *  所以 prepareAsync() 要靠網路連線才能讓串流真正開始 buffer - 這個 method
     *  只負責觸發, 不 block caller 等網路, 由 onPreparedListener 在真正取得資料、
     *  可以開始播放的那一刻才 start()。播歌時順便動一下的 triggerRandomFillerAction()
     *  (見 playLocalMusicFile() javadoc) 這裡沒有加 - 電台可以連續播好幾個小時, 不像
     *  一首歌那麼短, 不應該只因為「剛轉了台」就動一次, 和「播放時要看起來
     *  生動」這個原意不搭。 */
    public synchronized void playRadioStream(org.json.JSONObject station) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return; // 低電量鎖
        stopRadioPlaybackLocked();
        // 共用播放器：播電台時停掉本地音樂，避免兩路同時出聲；動作配樂亦停
        stopLocalMusicPlaybackLocked();
        ubxPlayer.stopVoice();
        if (station == null) {
            return;
        }
        String url = station.optString("url_resolved", "");
        if (url.isEmpty()) {
            url = station.optString("url", "");
        }
        if (url.isEmpty()) {
            return;
        }
        final String resolvedUrl = url;
        android.media.MediaPlayer player = null;
        try {
            player = new android.media.MediaPlayer();
            player.setAudioStreamType(AudioManager.STREAM_MUSIC);
            NetLog.out("radio-play", resolvedUrl);
            player.setDataSource(url);
            player.setOnPreparedListener(mp -> {
                synchronized (AudioCenter.this) { // 理由同 playLocalMusicFile 嘅 onPrepared
                    if (currentRadioPlayer != mp) return; // 已被停止／取代
                    mp.start();
                    // 共用頻譜/隨機動作 — 與本地音樂同一套
                    setupMusicVisualizerLocked(mp);
                    setupMusicEqualizerLocked(mp);
                    startSharedFillerLoop();
                }
            });
            player.setOnCompletionListener(mp -> {
                // 串流多數無限，但有限長度/轉址 EOS 會走到呢度——
                // 之前無 completion，清唔到 player＋頻譜＋disco 燈（咀無限呼吸留低）。
                synchronized (AudioCenter.this) {
                    releaseDoneRadioPlayerLocked(mp);
                }
            });
            player.setOnErrorListener((mp, what, extra) -> {
                synchronized (AudioCenter.this) {
                    releaseDoneRadioPlayerLocked(mp);
                }
                Log.w(TAG, "Radio stream playback error: what=" + what + " extra=" + extra
                        + " url=" + resolvedUrl);
                return true;
            });
            currentRadioPlayer = player;
            currentRadioStationId = station.optString("stationuuid");
            currentRadioStationName = station.optString("name");
            lastRadioStation = station;
            player.prepareAsync();
        } catch (Exception e) {
            Log.w(TAG, "Failed to play radio stream " + url, e);
            // 起唔到／setDataSource 炒：currentRadioPlayer 可能已經指向呢部
            // 爛 player（上面賦值咗），唔清嘅話下次轉台／stop 會撞到個死 reference。
            if (player != null) {
                try {
                    player.release();
                } catch (Throwable ignored) {
                }
            }
            currentRadioPlayer = null;
            currentRadioStationId = null;
            currentRadioStationName = null;
        }
    }

    /** 電台 OnCompletion/OnError 共用：release 那部 player、是 current 先清掉、
     *  （本地沒在播先）放共用頻譜、熄 disco 燈、停 filler（同 releaseDoneMusicPlayerLocked 對稱）。 */
    private void releaseDoneRadioPlayerLocked(android.media.MediaPlayer mp) {
        mp.release();
        if (currentRadioPlayer == mp) {
            currentRadioPlayer = null;
            currentRadioStationId = null;
            currentRadioStationName = null;
            }
        // 電台完／出錯時若本地也沒在播，才釋放共用資源
        if (currentMusicPlayer == null) {
            releaseMusicVisualizerLocked();
            releaseMusicEqualizerLocked();
        }
        discoPushOffIfEnabled();
        stopSharedFillerLoopIfIdle();
    }

    public synchronized void stopRadioPlayback() {
        stopRadioPlaybackLocked();
    }

    private void stopRadioPlaybackLocked() {
        MediaPlayerUtil.stopRelease(currentRadioPlayer);
        currentRadioPlayer = null;
        currentRadioStationId = null;
        currentRadioStationName = null;
        discoPushOffIfEnabled();
        // 共用頻譜/隨機動作：若本地仍在播，保留
        if (currentMusicPlayer == null) {
            releaseMusicVisualizerLocked();
            releaseMusicEqualizerLocked();
        }
        stopSharedFillerLoopIfIdle();
    }

    /** 最近一次電台搜尋結果快取 (self.media.search_radio 存低, play 時先比對，
     *  見 resolveRadioStation javadoc)。volatile 讀寫，任一 thread 都用得。 */
    private volatile java.util.List<org.json.JSONObject> lastRadioSearchResults;

    private static final String RADIO_BROWSER_API_HOST = "http://de1.api.radio-browser.info";
    /** 電台搜尋回傳數（三處：resolve 後備、HTTP endpoint、MCP tool 共用同一個 pool）。 */
    private static final int RADIO_SEARCH_LIMIT = 50;

    /** 官方文件要求每個 request 都帶一個有意義的 User-Agent (格式 appname/version),
     *  讓他們知道哪些 app 在用這個服務 - 這裡老實地帶上這個 project 的名字。 */
    private static final String RADIO_BROWSER_USER_AGENT = "OpenAlpha2/1.0";

    /** 用 Radio Browser 的 "Advanced station search" endpoint
     *  (/json/stations/search) 動態搜尋全世界電台 - 這個 API 完全公開、免費、不需要
     *  API key, 資料來自電台自己申報給這個公開 directory 的串流位址 (不是擷取
     *  受保護內容那種), 詳見官方文件 docs.radio-browser.info。
     *
     *  參數選擇：
     *  - order=votes&reverse=true: 最多人投好的電台排在前面, 有助於過濾掉死台/垃圾台
     *  - hidebroken=true: 不顯示 Radio Browser 定期健康檢查已知播不了的台
     *  - codec=MP3: 只要 MP3 - Android 5.1 的 MediaPlayer 對 MP3 支援最穩定,
     *    某些台用的 codec (AAC+ 變種、OGG 等) 在這個 API level 未必個個都播得了
     *  - is_https=false: 只要串流位址本身是 http (不是 https) 的台 - 這個才是
     *    真正根源 (見下), 和選哪個地方/哪個
     *    電台無關, 每一次 search_radio/play_radio call 都是同一個 exception。
     *
     *  根源 (logcat: java.security.cert.CertPathValidatorException: Trust
     *  anchor for certification path not found)：Android 5.1 (2015 年出廠) 的系統 CA store 沒有收錄現代 CA/certificate chain, 而且 Android 5.1
     *  無法 OTA 更新系統 CA store, 所以連 https 握手都過不了, 完全和選哪個電台
     *  無關: (1) 這個 API 本身 (RADIO_BROWSER_API_HOST) 已經改用 http 避開了
     *  問題; (2) 但 station 的 "url_resolved" 播放位址本身也可能是 https,
     *  MediaPlayer 播放 https 串流一樣走 Android 系統的 TLS 堆疊
     *  (android.security.net.config.RootTrustManager), 一樣會撞上同一個
     *  trust anchor 問題 - 所以這裡連搜尋結果都要選 is_https=false, 才能讓
     *  「找到的台」和「播得了的台」一致, 而不是搜尋 API 沒中招、實際播放又中招。
     *
     *  HLS (.m3u8 分段串流, 舊版 MediaPlayer 支援不穩定、部分還需要
     *  session/token) 這個特徵沒有直接開放做 API 參數, 在 resolveRadioStation()
     *  裡、播放之前檢查 station 的 "hls" 欄位來過濾掉。
     *
     *  沒有把整套 API filter (country/language/tag 等) 暴露給 LLM, 保持
     *  self.media.search_radio 的 schema 簡單、只要一個 query 就夠 - 這沿用
     *  self.media.play_music 用 fuzzy match 不用一大堆 filter 參數的同一套
     *  「LLM 用自然語言, 不用懂 API 細節」設計原則。query 直接餵給 "name" 這個
     *  參數 (Radio Browser 的 name 搜尋本身就是不分大小寫的 substring, 不用這台機器
     *  自己再做 fuzzy match)。在獨立 thread (由 HttpServer 的
     *  newCachedThreadPool 保證, 每個 HTTP request 已經在自己的 thread) 上執行
     *  blocking HttpURLConnection, 不在 UI thread 做, 安全性和其他 HTTP 直調一致。 */
    public java.util.List<org.json.JSONObject> searchRadioStations(String query, int limit)
            throws java.io.IOException, org.json.JSONException {
        String encodedQuery = java.net.URLEncoder.encode(query, "UTF-8");
        String urlStr = RADIO_BROWSER_API_HOST + "/json/stations/search?name=" + encodedQuery
                + "&order=random&reverse=true&hidebroken=true"
                + "&limit=" + limit;

        java.net.HttpURLConnection conn = null;
        try {
            java.net.URL url = new java.net.URL(urlStr);
            NetLog.out("radio-search", urlStr);
            conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("User-Agent", RADIO_BROWSER_USER_AGENT);

            int status = conn.getResponseCode();
            java.io.InputStream is = (status >= 200 && status < 300)
                    ? conn.getInputStream() : conn.getErrorStream();
            String responseText = is != null ? MainActivity.readFully(is) : "";
            if (status < 200 || status >= 300) {
                throw new java.io.IOException("Radio Browser search returned HTTP " + status);
            }
            org.json.JSONArray arr = new org.json.JSONArray(responseText);
            java.util.List<org.json.JSONObject> result = new java.util.ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                result.add(arr.getJSONObject(i));
            }
            lastRadioSearchResults = result;
            return result;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 尋找一個人類語言的電台名 - 先在 lastRadioSearchResults (最近一次
     *  self.media.search_radio/self.media.play_radio 觸發的搜尋結果) 裡做精確/
     *  substring 比對, 找不到才把這個 query 本身當成一個新的搜尋詞、再打一次
     *  Radio Browser API。這樣設計的原因: (1) LLM 常常會先 search_radio 取得
     *  幾個候選再由用戶或自己選一個名, 這種情況應該從已有的結果裡選,
     *  不應該重新打 API (慢、也可能因為 order=votes 的隨機性選到別的台); (2) 如果
     *  LLM 或用戶直接只說一個電台名 (例如 "播BBC")、之前又沒搜過, 這個
     *  method 也應該自己處理好, 不用逼 LLM 一定要分兩步做。找不到就回傳 null -
     *  和 resolveActionId()/resolveLocalMusicFile() 一致的「信心不足就說找不到,
     *  不亂猜」原則。 */
    public org.json.JSONObject resolveRadioStation(String query) throws java.io.IOException,
            org.json.JSONException {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return null;

        java.util.List<org.json.JSONObject> cached = lastRadioSearchResults;
        if (cached != null) {
            for (org.json.JSONObject s : cached) {
                if (q.equals(s.optString("stationuuid"))) return s;
            }
            for (org.json.JSONObject s : cached) {
                if (q.equalsIgnoreCase(s.optString("name"))) return s;
            }
            String qLower = q.toLowerCase(java.util.Locale.US);
            for (org.json.JSONObject s : cached) {
                String nameLower = s.optString("name").toLowerCase(java.util.Locale.US);
                if (!nameLower.isEmpty()
                        && (qLower.contains(nameLower) || nameLower.contains(qLower))) {
                    return s;
                }
            }
        }

        // Cache 裡找不到 (或者根本沒搜過) - 把這個 query 當成新搜尋詞, 打一次
        // Radio Browser, 選第一個不是 HLS 的結果 (HLS 在舊版 MediaPlayer 支援
        // 不穩定, 直接跳過)。
        java.util.List<org.json.JSONObject> fresh = searchRadioStations(q, RADIO_SEARCH_LIMIT);
        lastRadioSearchResults = fresh;
        for (org.json.JSONObject s : fresh) {
            if (s.optInt("hls", 0) == 0) {
                return s;
            }
        }
        return fresh.isEmpty() ? null : fresh.get(0);
    }

    /** 在獨立 thread 上選一個隨機動作 (actionDirect.resolveRandomActionId())
     *  並播放, fire-and-forget、不理會成功失敗、不 block caller - 供 TTS "start"
     *  event 和 self.media.play_music 共用, 兩者想要的是完全同一種「動一下讓
     *  機器人看起來生動一點」效果。不在 WebSocket read loop thread/HTTP worker
     *  thread 上直接做 blocking call，一律開獨立 thread。 */
    public void triggerRandomFillerAction() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String randomId = actionDirect.resolveRandomActionId();
                if (randomId != null) {
                    actionDirect.playActionDirect(randomId);
                }
            }
        }, "XiaozhiAutoRandomAction").start();
    }

    /** 本地音樂專用觸發：同 triggerRandomFillerAction 一樣開獨立 thread 播隨機動作，
     *  但播之前（resolve 後、play 前各驗一次 localMusicPaused）——閂埋「filler tick
     *  同用戶按 pause 撞車，中間先排到嘅動作喺企直之後又播返出嚟」嗰條罅。
     *  電台/TTS 共用嗰條 triggerRandomFillerAction 唔用呢個（電台無暫停概念）。 */
    private void triggerMusicFillerAction() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (localMusicPaused) return;
                String randomId = actionDirect.resolveRandomActionId();
                if (randomId == null || localMusicPaused) return;
                actionDirect.playActionDirect(randomId);
            }
        }, "MusicFillerAction").start();
    }

    /** 本地音樂 tab 的拖放上傳功能 - 瀏覽器把檔案內容原封不動 POST
     *  到這個 endpoint (?name=<原本檔名>), 寫入 LOCAL_MUSIC_DIR。檔名只做
     *  sanitizeUploadFilename() (去掉路徑分隔符/上層目錄嘗試), 不做內容檢查
     *  (例如是否真的是一個有效的音訊檔) - 沿用 listLocalMusicFiles() 一致的原則:
     *  只看副檔名, 真正播不播得了留給 MediaPlayer.prepareAsync() 時自然
     *  onError, 不在這裡重複做判斷。副檔名要在 LOCAL_MUSIC_EXTENSIONS 裡面才
     *  收 (避免用這個 endpoint 上載任意檔案類型到機身)。如果 LOCAL_MUSIC_DIR
     *  還未存在 (第一次用這個功能), 順手 mkdirs()。 */
    public HttpServer.ApiResponse handleMusicUpload(Map<String, String> query, byte[] body) {
        String rawName = query.get("name");
        if (rawName == null || rawName.trim().isEmpty()) {
            return HttpServer.ApiResponse.error("name query parameter is required");
        }
        String safeName = sanitizeUploadFilename(rawName);
        if (safeName.isEmpty()) {
            return HttpServer.ApiResponse.error("invalid file name");
        }
        int dot = safeName.lastIndexOf('.');
        String ext = dot >= 0 && dot < safeName.length() - 1
                ? safeName.substring(dot + 1).toLowerCase(java.util.Locale.US) : "";
        if (!LOCAL_MUSIC_EXTENSIONS.contains(ext)) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"unsupported file type: ."
                    + MainActivity.jsonSafe(ext) + "\"}");
        }
        if (body == null || body.length == 0) {
            return HttpServer.ApiResponse.error("empty file body");
        }
        try {
            if (!LOCAL_MUSIC_DIR.exists() && !LOCAL_MUSIC_DIR.mkdirs()) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"failed to create music folder\"}");
            }
            java.io.File dest = new java.io.File(LOCAL_MUSIC_DIR, safeName);
            // 避免撞名覆蓋另一首已經存在的歌 - 自動加 " (2)"/" (3)" 這類尾綴,
            // 和瀏覽器下載檔案撞名那種做法一致, 用戶預期不會「悄悄蓋掉舊檔」。
            dest = uniqueFileFor(dest);
            // 先寫 .part（唔喺 LOCAL_MUSIC_EXTENSIONS，唔會出現喺歌單），成功先 rename：
            // 寫到一半失敗（磁碟滿／斷線）唔會留低一首殘缺嘅「歌」。
            java.io.File tmp = new java.io.File(LOCAL_MUSIC_DIR, dest.getName() + ".part");
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
                fos.write(body);
            } catch (java.io.IOException | RuntimeException writeErr) {
                tmp.delete();
                throw writeErr;
            }
            if (!tmp.renameTo(dest)) {
                tmp.delete();
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"failed to finalize uploaded file\"}");
            }
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"name\":\""
                    + MainActivity.jsonSafe(dest.getName()) + "\",\"sizeBytes\":" + body.length + "}");
        } catch (Exception e) {
            Log.w(TAG, "Music upload failed for " + safeName, e);
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\""
                    + MainActivity.jsonSafe(String.valueOf(e.getMessage())) + "\"}");
        }
    }

    /** 只保留檔名本身的最後一截 (new File(name).getName() 已經剝掉任何
     *  "../"/"/" 這類路徑成分), 再去掉頭尾的空白, 保證寫入 LOCAL_MUSIC_DIR
     *  的結果一定在這個資料夾裡面, 不會因為用戶 (或惡意請求) 在檔名中夾帶
     *  路徑分隔符而寫到第二個資料夾裡。
     *  先將 Windows 式反斜線轉正斜線——Linux 上 getName() 不懂剝
     *  "a\b"，不轉換會整個 "a\b" 當檔名（寫入不會出問題但奇怪；轉了取最後一截才對）。*/
    private static String sanitizeUploadFilename(String rawName) {
        String base = new java.io.File(rawName.trim().replace('\\', '/')).getName();
        return base.trim();
    }

    /** 如果 candidate 已經存在, 在副檔名前面加 " (2)"、" (3)"... 直到找到一個
     *  未用過的檔名為止, 保證上傳永遠不會覆蓋一首已經存在的歌。*/
    static java.io.File uniqueFileFor(java.io.File candidate) {
        if (!candidate.exists()) return candidate;
        String name = candidate.getName();
        int dot = name.lastIndexOf('.');
        String base = dot >= 0 ? name.substring(0, dot) : name;
        String ext = dot >= 0 ? name.substring(dot) : "";
        java.io.File parent = candidate.getParentFile();
        int n = 2;
        java.io.File next;
        do {
            next = new java.io.File(parent, base + " (" + n + ")" + ext);
            n++;
        } while (next.exists());
        return next;
    }

    // -- HTTP endpoints (handleApi 轉調，參數校驗照舊經 ApiValidator) ----------

    public HttpServer.ApiResponse localMusicList() {
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"files\":[");
        boolean first = true;
        for (java.io.File f : listLocalMusicFiles()) {
            if (!first) sb.append(",");
            first = false;
            // sizeBytes 供音樂 tab 檔案清單顯示大小；舊有語音/小智呼叫路徑
            // (resolveLocalMusicFile 只看 "name") 不受影響，純多一個 key。
            sb.append("{\"name\":\"").append(MainActivity.jsonSafe(f.getName())).append("\",")
                    .append("\"sizeBytes\":").append(f.length()).append("}");
        }
        sb.append("]}");
        return HttpServer.ApiResponse.ok(sb.toString());
    }

    public HttpServer.ApiResponse localMusicPlay(Map<String, String> query) {
        String name = ApiValidator.require(query, "name");
        java.io.File resolved = resolveLocalMusicFile(name);
        if (resolved == null) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"file not found\"}");
        }
        playLocalMusicFile(resolved);
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"playing\":\""
                + MainActivity.jsonSafe(resolved.getName()) + "\"}");
    }

    public HttpServer.ApiResponse localMusicStop() {
        stopLocalMusicPlayback();
        return HttpServer.ApiResponse.okTrue();
    }

    // 供瀏覽器音樂 tab 用的播放狀態/進度/音量 endpoint - 純讀/寫
    // currentMusicPlayer 已有狀態，不改播放邏輯。
    public HttpServer.ApiResponse localMusicStatus() {
        synchronized (this) {
            android.media.MediaPlayer mp = currentMusicPlayer;
            int stopSeq = musicStopSeq;
            if (mp == null) {
                String err = lastMusicError;
                String errVideoId = lastMusicErrorVideoId;
                return HttpServer.ApiResponse.ok("{\"ok\":true,\"hasTrack\":false,"
                        + "\"playing\":false,\"positionMs\":0,\"durationMs\":0,\"name\":null,"
                        + "\"source\":null,\"videoId\":null,"
                        + "\"lastError\":" + (err != null ? "\"" + MainActivity.jsonSafe(err) + "\"" : "null") + ","
                        + "\"lastErrorVideoId\":" + (errVideoId != null ? "\"" + MainActivity.jsonSafe(errVideoId) + "\"" : "null") + ","
                        + "\"stopSeq\":" + stopSeq + "}");
            }
            boolean playing = false;
            int pos = 0;
            int dur = 0;
            // prepareAsync() 未完成嗰段窗口絕對唔可以調呢幾個 getter：native 層唔會擲
            // exception，而係 post MEDIA_ERROR(-38,0) 去 onError，個 player 即刻被 release。
            // 所以未 prepared 就直接用預設值 0/false，唔好碰 MediaPlayer。
            if (isMusicPlayerReadyLocked(mp)) {
                try {
                    playing = mp.isPlaying();
                    pos = mp.getCurrentPosition();
                    dur = mp.getDuration();
                } catch (Exception e) {
                    // 已 release／無效：當冇資料。
                }
            }
            String name = currentMusicTrackName;
            String source = currentMusicSource;
            String videoId = currentYouTubeVideoId;
            int knownDur = currentYouTubeDurationMs;
            if ("youtube".equals(source) && knownDur > dur) dur = knownDur;
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"hasTrack\":true,"
                    + "\"playing\":" + playing + ","
                    + "\"positionMs\":" + pos + ","
                    + "\"durationMs\":" + dur + ","
                    + "\"name\":" + (name != null ? "\"" + MainActivity.jsonSafe(name) + "\"" : "null") + ","
                    + "\"source\":" + (source != null ? "\"" + MainActivity.jsonSafe(source) + "\"" : "null") + ","
                    + "\"videoId\":" + (videoId != null ? "\"" + MainActivity.jsonSafe(videoId) + "\"" : "null") + ","
                    + "\"stopSeq\":" + stopSeq + "}");
        }
    }

    public HttpServer.ApiResponse localMusicSeek(Map<String, String> query) {
        int ms = ApiValidator.requireInt(query, "ms");
        synchronized (this) {
            if (currentMusicPlayer == null) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"no track loaded\"}");
            }
            if (!isMusicPlayerReadyLocked(currentMusicPlayer)) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"track still loading\"}");
            }
            try {
                currentMusicPlayer.seekTo(ms);
            } catch (Exception e) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\""
                        + MainActivity.jsonSafe(String.valueOf(e.getMessage())) + "\"}");
            }
        }
        return HttpServer.ApiResponse.okTrue();
    }

    public HttpServer.ApiResponse localMusicVolume(Map<String, String> query) {
        int pct = ApiValidator.requireVolumePercent(query);
        float v = pct / 100f;
        synchronized (this) {
            if (currentMusicPlayer == null) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"no track loaded\"}");
            }
            try {
                currentMusicPlayer.setVolume(v, v);
            } catch (Exception e) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\""
                        + MainActivity.jsonSafe(String.valueOf(e.getMessage())) + "\"}");
            }
        }
        return HttpServer.ApiResponse.okTrue();
    }

    // -- Media volume: STREAM_MUSIC, same stream the +/- gesture buttons and
    // the walkie-talkie/TTS playback all use (see MainActivity
    // registerGestureController()/startVolumeRepeat()) - so this slider and
    // the physical +/- pads stay in sync with each other.
    public HttpServer.ApiResponse systemVolumeGet() {
        AudioManager audioManager =
                (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
        int max = audioManager != null
                ? audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : 0;
        int cur = audioManager != null
                ? audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) : 0;
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"volume\":" + cur
                + ",\"max\":" + max + "}");
    }

    public HttpServer.ApiResponse systemVolumeSet(Map<String, String> query) {
        AudioManager audioManager =
                (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) {
            return HttpServer.ApiResponse.error("AudioManager not available");
        }
        int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int vol = ApiValidator.requireInt(query, "level");
        vol = Math.max(0, Math.min(max, vol));
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0);
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"volume\":" + vol + ",\"max\":" + max + "}");
    }

    /** 語音 FUNCTION 共用：行一格系統音量（同頭頂 +/- pad 的 stepVolume 同語義，
     *  STREAM_MUSIC + SHOW_UI + PLAY_SOUND）。任意線程可調，SemanticCenter 經此行
     *  volumeup/volumedown 真動作，不再得把口。 */
    public void adjustSystemVolume(boolean up) {
        try {
            AudioManager audioManager =
                    (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
            if (audioManager == null) return;
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    up ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI | AudioManager.FLAG_PLAY_SOUND);
        } catch (Exception e) {
            Log.w(TAG, "adjustSystemVolume failed", e);
        }
    }

    /** GamepadCenter 共用：本地音樂隨機一首。無歌回 null，有歌即播並回檔名。
     *  任意線程可調（內已 synchronized）。 */
    public synchronized String playRandomLocalMusic() {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return "low battery power lock"; // 低電量鎖
        java.util.List<java.io.File> files = listLocalMusicFiles();
        if (files.isEmpty()) return null;
        java.io.File f = files.get(new java.util.Random().nextInt(files.size()));
        playLocalMusicFile(f);
        return f.getName();
    }

    /** 語音 FUNCTION 共用：本地音樂播第一首（檔名排序首個）。無歌回 null，
     *  有歌即播並回檔名。任意線程可調（內已 synchronized）。 */
    public synchronized String playFirstLocalMusic() {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return "low battery power lock"; // 低電量鎖
        java.util.List<java.io.File> files = listLocalMusicFiles();
        if (files.isEmpty()) return null;
        java.io.File first = files.get(0);
        playLocalMusicFile(first);
        return first.getName();
    }

    /** 語音 FUNCTION 共用：下一首（按檔名排序，循環；無 current 當第一首）。
     *  無歌回 null，有歌即播並回檔名。 */
    public synchronized String playNextLocalMusic() {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return "low battery power lock"; // 低電量鎖
        java.util.List<java.io.File> files = listLocalMusicFiles();
        if (files.isEmpty()) return null;
        int idx = indexOfCurrentTrackLocked(files);
        int next = (idx < 0) ? 0 : (idx + 1) % files.size();
        java.io.File f = files.get(next);
        playLocalMusicFile(f);
        return f.getName();
    }

    /** 語音 FUNCTION 共用：上一首（按檔名排序，循環；無 current 當最尾一首）。 */
    public synchronized String playPrevLocalMusic() {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return "low battery power lock"; // 低電量鎖
        java.util.List<java.io.File> files = listLocalMusicFiles();
        if (files.isEmpty()) return null;
        int idx = indexOfCurrentTrackLocked(files);
        int prev = (idx < 0) ? files.size() - 1 : (idx - 1 + files.size()) % files.size();
        java.io.File f = files.get(prev);
        playLocalMusicFile(f);
        return f.getName();
    }

    /** 在已排序歌單中搵 currentMusicTrackName 下標，搵唔到回 -1。 */
    private int indexOfCurrentTrackLocked(java.util.List<java.io.File> files) {
        String cur = currentMusicTrackName;
        if (cur == null) return -1;
        for (int i = 0; i < files.size(); i++) {
            if (cur.equals(files.get(i).getName())) return i;
        }
        return -1;
    }
    // audio spectrum - 回傳最近一次 FFT 算出的頻譜
    // (MUSIC_SPECTRUM_BANDS 條, 每條 0-255), 前端 ~100ms 輪詢一次畫 bar。
    // 沒播歌/Visualizer 建不起來就全部回傳 0。
    public HttpServer.ApiResponse localMusicSpectrum() {
        StringBuilder sbSpec = new StringBuilder("{\"ok\":true,\"bands\":[");
        synchronized (this) {
            for (int i = 0; i < MUSIC_SPECTRUM_BANDS; i++) {
                if (i > 0) sbSpec.append(",");
                sbSpec.append(musicSpectrumBands[i]);
            }
        }
        sbSpec.append("]}");
        return HttpServer.ApiResponse.ok(sbSpec.toString());
    }

    // 真・暫停/恢復 - MediaPlayer.pause() 之後播放位置一直記住, 之後 start()
    // 就從那裡繼續, 不用從頭播放。暫停語義同「⏹ 全部停止」嘅動作部分睇齊：
    // 停 filler 循環＋截停兼播回位動作企返直；resume 先重啟循環再郁。
    public HttpServer.ApiResponse localMusicPause() {
        synchronized (this) {
            if (currentMusicPlayer == null) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"no track loaded\"}");
            }
            if (!isMusicPlayerReadyLocked(currentMusicPlayer)) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"track still loading\"}");
            }
            try {
                currentMusicPlayer.pause();
                // pause 即熄燈（唔等過期，個嘴唔會自己熄），兼 hold 住尾音幀唔好再推。
                discoPauseHold = true;
                discoPushOffIfEnabled();
            } catch (Exception e) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\""
                        + MainActivity.jsonSafe(String.valueOf(e.getMessage())) + "\"}");
            }
            pauseMusicFillerLocked();
        }
        stopPausedMusicAction();
        return HttpServer.ApiResponse.okTrue();
    }

    public HttpServer.ApiResponse localMusicResume() {
        synchronized (this) {
            if (currentMusicPlayer == null) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"no track loaded\"}");
            }
            if (!isMusicPlayerReadyLocked(currentMusicPlayer)) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"track still loading\"}");
            }
            try {
                currentMusicPlayer.start();
                discoPauseHold = false; // resume：有聲第一幀即推返
            } catch (Exception e) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\""
                        + MainActivity.jsonSafe(String.valueOf(e.getMessage())) + "\"}");
            }
            resumeMusicFillerLocked();
        }
        return HttpServer.ApiResponse.okTrue();
    }

    /** pause 共用段（要持有 this 鎖）：先立 localMusicPaused 旗，停本地循環，
     *  電台無播先停埋共用循環（電台播緊要留返畀電台）。in-flight 嘅 tick/worker
     *  見旗即收，唔會再觸發新動作。 */
    private void pauseMusicFillerLocked() {
        localMusicPaused = true;
        stopMusicFillerActionLoop();
        if (currentRadioPlayer == null) {
            stopSharedFillerLoop();
        }
    }

    /** resume 共用段（要持有 this 鎖）：淨係之前 pause 過先重啟循環（唔係會疊多條
     *  loop 一齊 tick），即刻郁一下，再排定時循環。 */
    private void resumeMusicFillerLocked() {
        if (!localMusicPaused) return;
        localMusicPaused = false;
        startMusicFillerActionLoop(currentMusicPlayer);
        startSharedFillerLoop();
        if (isMusicFillerActionEnabled()) {
            triggerMusicFillerAction();
        }
    }

    /** pause 後截停兼播回位動作企返直 — 同「⏹ 全部停止」嘅 action/stop 同語義
     *  （見 ActionDirect.stopActionWithRecovery），fire-and-forget，失敗唔影響 pause 回 ok。 */
    private void stopPausedMusicAction() {
        try {
            actionDirect.stopActionWithRecovery();
        } catch (Throwable t) {
            Log.w(TAG, "localMusicPause stopAction failed", t);
        }
    }

    /** GamepadCenter／手柄映射共用：有載入即暫停（同 localMusicPause 同語義，
     *  無 track 即 false）。任意線程可調。 */
    public synchronized boolean pauseLocalMusicNow() {
        if (!isMusicPlayerReadyLocked(currentMusicPlayer)) return false;
        try {
            currentMusicPlayer.pause();
            discoPauseHold = true;
            discoPushOffIfEnabled();
        } catch (Exception e) {
            Log.w(TAG, "pauseLocalMusicNow failed", e);
            return false;
        }
        pauseMusicFillerLocked();
        stopPausedMusicAction();
        return true;
    }

    /** GamepadCenter／手柄映射共用：播緊唔緊（MediaPlayer.isPlaying），
     *  任意線程可調（music_toggle 用）。 */
    public synchronized boolean isLocalMusicPlayingNow() {
        try {
            return isMusicPlayerReadyLocked(currentMusicPlayer) && currentMusicPlayer.isPlaying();
        } catch (Throwable t) {
            return false;
        }
    }

    /** GamepadCenter／手柄映射共用：有載入即繼續（同 localMusicResume 同語義，
     *  無 track 即 false）。任意線程可調。 */
    public synchronized boolean resumeLocalMusicNow() {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return false; // 低電量鎖
        if (!isMusicPlayerReadyLocked(currentMusicPlayer)) return false;
        try {
            currentMusicPlayer.start();
            discoPauseHold = false;
        } catch (Exception e) {
            Log.w(TAG, "resumeLocalMusicNow failed", e);
            return false;
        }
        resumeMusicFillerLocked();
        return true;
    }

    // 「播歌隨機動作」開關 - 預設 true。
    public HttpServer.ApiResponse fillerActionGet() {
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"enabled\":"
                + isMusicFillerActionEnabled() + "}");
    }

    public HttpServer.ApiResponse fillerActionSet(Map<String, String> query) {
        boolean enabled = ApiValidator.requireBoolean(query, "enabled");
        prefs().edit().putBoolean(PREF_MUSIC_FILLER_ACTION_ENABLED, enabled).apply();
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"enabled\":" + enabled + "}");
    }

    /** 映射共用：播歌隨機動作單鍵 toggle。恒 true（prefs 寫入即算做咗）。 */
    public synchronized boolean toggleFillerAction() {
        boolean next = !isMusicFillerActionEnabled();
        prefs().edit().putBoolean(PREF_MUSIC_FILLER_ACTION_ENABLED, next).apply();
        return true;
    }

    /** 映射共用：EQ preset 單鍵 toggle（已係該 preset 即返 normal，否則切過去＋開）。 */
    public synchronized boolean toggleEqPreset(String preset) {
        if (preset == null || !MusicEq.isPreset(preset)) return false;
        String cur = eqPreset();
        java.util.Map<String, String> q = new java.util.HashMap<>();
        q.put("enabled", "true");
        q.put("preset", cur.equals(preset) ? MusicEq.NORMAL : preset);
        try {
            musicEqSet(q);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "toggleEqPreset failed", t);
            return false;
        }
    }

    /** 映射共用：播收藏電台（先按 stationuuid，唔啱再按 name 大小寫無關搵；
     *  搵唔到回 false）。播到即順手記低做上次電台（radio_toggle 重播用）。 */
    public synchronized boolean playFavoriteNow(String key) {
        if (key == null || key.trim().isEmpty()) return false;
        key = key.trim();
        try {
            for (org.json.JSONObject fav : loadRadioFavoritesLocked()) {
                String uuid = fav.optString("stationuuid", "");
                String name = fav.optString("name", "");
                if (key.equals(uuid) || key.equalsIgnoreCase(name)) {
                    playRadioStream(fav);
                    return true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "playFavoriteNow failed", t);
        }
        return false;
    }

    // -- FM/網絡電台 (經 Radio Browser API, radio-browser.info, 動態搜全
    // 世界公開電台 - 見 searchRadioStations()/resolveRadioStation() 的
    // javadoc, 這台機器不再內建任何寫死的電台清單) - "search" 對應
    // self.media.search_radio, "play" 用 resolveRadioStation() 做人類
    // 語言名比對 (先比對 lastRadioSearchResults, 比對不到就直接當新搜尋詞打
    // API)。多加一個 "status" 供前端面板顯示「目前正在播哪個台」用 (電台沒有
    // 檔名那麼直觀, 用戶自己按「轉台」之後有需要知道結果)。這兩個 endpoint
    // 內部會打網路, 和 MCP tool 那邊不同 (那邊有外層 try/catch(Exception)
    // 包住整個 switch), handleApi() 沒有, 所以這裡自己要包一層 try/catch
    // 把 IOException/JSONException 轉成正常的 {"ok":false,...} 回應,
    // 不可以讓 exception 直接飛出 handleApi()。
    public HttpServer.ApiResponse radioSearch(Map<String, String> query) {
        String q = ApiValidator.require(query, "query");
        try {
            java.util.List<org.json.JSONObject> found = searchRadioStations(q, RADIO_SEARCH_LIMIT);
            lastRadioSearchResults = found;
            StringBuilder sb = new StringBuilder("{\"ok\":true,\"stations\":[");
            boolean first = true;
            for (org.json.JSONObject s : found) {
                if (!first) sb.append(",");
                first = false;
                // favorites/add 需要直播位址＋uuid 才能免搜尋直播，故一併回傳（ additive，不影響舊前端只讀 name/country）。
                sb.append("{\"name\":\"").append(MainActivity.jsonSafe(s.optString("name")))
                        .append("\",\"country\":\"").append(MainActivity.jsonSafe(s.optString("country")))
                        .append("\",\"stationuuid\":\"").append(MainActivity.jsonSafe(s.optString("stationuuid")))
                        .append("\",\"url\":\"").append(MainActivity.jsonSafe(s.optString("url")))
                        .append("\",\"url_resolved\":\"").append(MainActivity.jsonSafe(s.optString("url_resolved")))
                        .append("\"}");
            }
            sb.append("]}");
            return HttpServer.ApiResponse.ok(sb.toString());
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\""
                    + MainActivity.jsonSafe("radio search failed: " + e.getMessage()) + "\"}");
        }
    }

    public HttpServer.ApiResponse radioPlay(Map<String, String> query) {
        String name = ApiValidator.require(query, "name");
        try {
            org.json.JSONObject resolved = resolveRadioStation(name);
            if (resolved == null) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"station not found\"}");
            }
            playRadioStream(resolved);
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"playing\":\""
                    + MainActivity.jsonSafe(resolved.optString("name")) + "\"}");
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\""
                    + MainActivity.jsonSafe("radio search failed: " + e.getMessage()) + "\"}");
        }
    }

    public HttpServer.ApiResponse radioPlayUrl(Map<String, String> query) {
        String url = ApiValidator.require(query, "url");
        String nameHint = ApiValidator.optionalNullable(query, "name");
        try {
            // 供前端直連 radio-browser.info fallback 用 — 瀏覽器自己
            // fetch 完搜尋結果 (繞過機械人本身 DNS/無外網問題看列表), 再將選中台的
            // url_resolved 直接送來此 endpoint 播放, 不再經 resolveRadioStation()
            // 重新打一次 Radio Browser API (那步在機械人無外網時必定失敗)。
            org.json.JSONObject station = new org.json.JSONObject();
            station.put("url_resolved", url);
            station.put("url", url);
            station.put("name", nameHint != null ? nameHint : url);
            station.put("stationuuid", "frontend-" + System.currentTimeMillis());
            playRadioStream(station);
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"playing\":\""
                    + MainActivity.jsonSafe(station.optString("name")) + "\"}");
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\""
                    + MainActivity.jsonSafe("radio play_url failed: " + e.getMessage()) + "\"}");
        }
    }

    public HttpServer.ApiResponse radioStop() {
        stopRadioPlayback();
        return HttpServer.ApiResponse.okTrue();
    }

    /** 映射共用：電台單鍵 toggle（播緊即停，停緊即重播上次電台；無上次回 false）。 */
    public synchronized boolean toggleRadio() {
        try {
            if (currentRadioPlayer != null) {
                boolean playing = false;
                try {
                    playing = currentRadioPlayer.isPlaying();
                } catch (Throwable ignored) {
                }
                if (playing) {
                    stopRadioPlayback();
                    return true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "toggleRadio stop failed", t);
        }
        org.json.JSONObject last = lastRadioStation;
        if (last == null) return false;
        try {
            playRadioStream(last);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "toggleRadio replay failed", t);
            return false;
        }
    }

    public HttpServer.ApiResponse radioStatus() {
        String id = currentRadioStationId;
        if (id == null) {
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"playing\":false}");
        }
        String currentName = currentRadioStationName;
        boolean fav = isRadioFavorite(id, currentName == null ? "" : currentName);
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"playing\":true,\"id\":\""
                + MainActivity.jsonSafe(id) + "\",\"name\":\""
                + MainActivity.jsonSafe(currentName == null ? "" : currentName)
                + "\",\"favorite\":" + fav + "}");
    }

    // -- 網絡電台收藏 (favorites)：機身 SharedPreferences 持久化，多瀏覽器共用 --
    // 動機：search 每次回 50 個隨機結果，下次再搜同一個詞未必再出現；常用台應一鍵直播、
    // 免搜尋（尤其機械人無外網時，經 play_url 用收藏的 url_resolved 仍可播 http 台）。
    // 形狀：JSONArray 字串，每項 {name*, country, stationuuid, url, url_resolved}；
    // 去重：uuid 非空且相等即同一台，否則 name 大小寫無關相等即同一台（frontend- 臨時
    // uuid 每次不同，靠 name 比對）；上限 RADIO_FAVORITES_MAX，超出丟最舊。

    /** 讀出收藏（內部用，回傳可變 List，呼叫方自行同步；壞字串即當空並清掉）。 */
    private synchronized java.util.List<org.json.JSONObject> loadRadioFavoritesLocked() {
        java.util.List<org.json.JSONObject> out = new java.util.ArrayList<>();
        String raw;
        try {
            raw = prefs().getString(PREF_RADIO_FAVORITES, "[]");
        } catch (Throwable t) {
            return out;
        }
        if (raw == null || raw.trim().isEmpty()) return out;
        try {
            org.json.JSONArray arr = new org.json.JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String n = o.optString("name", "").trim();
                if (n.isEmpty()) continue;
                out.add(o);
            }
        } catch (Exception e) {
            Log.w(TAG, "radio favorites parse failed, reset", e);
            try {
                prefs().edit().remove(PREF_RADIO_FAVORITES).apply();
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private synchronized void saveRadioFavoritesLocked(java.util.List<org.json.JSONObject> list) {
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            int cap = Math.min(list.size(), RADIO_FAVORITES_MAX);
            for (int i = 0; i < cap; i++) arr.put(list.get(i));
            prefs().edit().putString(PREF_RADIO_FAVORITES, arr.toString()).apply();
        } catch (Throwable t) {
            Log.w(TAG, "radio favorites save failed", t);
        }
    }

    private static boolean sameRadioStation(String uuidA, String nameA, String uuidB, String nameB) {
        String a = uuidA == null ? "" : uuidA.trim();
        String b = uuidB == null ? "" : uuidB.trim();
        // frontend- 臨時 uuid 每次播放都不同，不可作身份比對，只靠 name。
        boolean aTemp = a.startsWith("frontend-");
        boolean bTemp = b.startsWith("frontend-");
        if (!a.isEmpty() && !b.isEmpty() && !aTemp && !bTemp && a.equals(b)) return true;
        String na = nameA == null ? "" : nameA.trim();
        String nb = nameB == null ? "" : nameB.trim();
        return !na.isEmpty() && na.equalsIgnoreCase(nb);
    }

    /** 目前播緊的台是否已收藏（供 radioStatus 回 favorite 旗）。 */
    public synchronized boolean isRadioFavorite(String stationuuid, String name) {
        java.util.List<org.json.JSONObject> favs = loadRadioFavoritesLocked();
        for (org.json.JSONObject f : favs) {
            if (sameRadioStation(stationuuid, name, f.optString("stationuuid"), f.optString("name"))) return true;
        }
        return false;
    }

    private static String radioFavoritesToJson(java.util.List<org.json.JSONObject> favs) {
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"favorites\":[");
        boolean first = true;
        for (org.json.JSONObject f : favs) {
            if (!first) sb.append(",");
            first = false;
            sb.append("{\"name\":\"").append(MainActivity.jsonSafe(f.optString("name")))
                    .append("\",\"country\":\"").append(MainActivity.jsonSafe(f.optString("country")))
                    .append("\",\"stationuuid\":\"").append(MainActivity.jsonSafe(f.optString("stationuuid")))
                    .append("\",\"url\":\"").append(MainActivity.jsonSafe(f.optString("url")))
                    .append("\",\"url_resolved\":\"").append(MainActivity.jsonSafe(f.optString("url_resolved")))
                    .append("\"}");
        }
        sb.append("]}");
        return sb.toString();
    }

    public synchronized HttpServer.ApiResponse radioFavoritesList() {
        return HttpServer.ApiResponse.ok(radioFavoritesToJson(loadRadioFavoritesLocked()));
    }

    public synchronized HttpServer.ApiResponse radioFavoritesAdd(Map<String, String> query) {
        String name = ApiValidator.require(query, "name").trim();
        if (name.isEmpty()) throw new IllegalArgumentException("missing required parameter: name");
        String country = ApiValidator.optional(query, "country", "");
        String stationuuid = ApiValidator.optional(query, "stationuuid", "");
        String url = ApiValidator.optional(query, "url", "");
        String urlResolved = ApiValidator.optional(query, "url_resolved", "");
        java.util.List<org.json.JSONObject> favs = loadRadioFavoritesLocked();
        org.json.JSONObject existing = null;
        for (org.json.JSONObject f : favs) {
            if (sameRadioStation(stationuuid, name, f.optString("stationuuid"), f.optString("name"))) {
                existing = f;
                break;
            }
        }
        try {
            if (existing != null) {
                // 已收藏：補齊欄位（例如上次缺 url、今次有），保留原位。
                existing.put("name", name);
                if (!country.isEmpty()) existing.put("country", country);
                if (!stationuuid.isEmpty()) existing.put("stationuuid", stationuuid);
                if (!url.isEmpty()) existing.put("url", url);
                if (!urlResolved.isEmpty()) existing.put("url_resolved", urlResolved);
            } else {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("name", name);
                o.put("country", country == null ? "" : country);
                o.put("stationuuid", stationuuid == null ? "" : stationuuid);
                o.put("url", url == null ? "" : url);
                o.put("url_resolved", urlResolved == null ? "" : urlResolved);
                favs.add(0, o);
                while (favs.size() > RADIO_FAVORITES_MAX) favs.remove(favs.size() - 1);
            }
        } catch (Exception e) {
            return HttpServer.ApiResponse.error("radio favorites add failed: " + e.getMessage());
        }
        saveRadioFavoritesLocked(favs);
        return HttpServer.ApiResponse.ok(radioFavoritesToJson(favs));
    }

    public synchronized HttpServer.ApiResponse radioFavoritesRemove(Map<String, String> query) {
        String name = ApiValidator.optionalNullable(query, "name");
        String stationuuid = ApiValidator.optionalNullable(query, "stationuuid");
        String n = name == null ? "" : name.trim();
        String u = stationuuid == null ? "" : stationuuid.trim();
        if (n.isEmpty() && u.isEmpty()) {
            throw new IllegalArgumentException("missing required parameter: name or stationuuid");
        }
        java.util.List<org.json.JSONObject> favs = loadRadioFavoritesLocked();
        java.util.Iterator<org.json.JSONObject> it = favs.iterator();
        boolean removed = false;
        while (it.hasNext()) {
            org.json.JSONObject f = it.next();
            // 任一命中即刪：uuid 精確相等，或 name 大小寫無關相等（frontend- 臨時
            // uuid 每次不同，對唔上時靠 name 命中，免刪唔到）。
            boolean uuidHit = !u.isEmpty() && u.equals(f.optString("stationuuid"));
            boolean nameHit = !n.isEmpty() && n.equalsIgnoreCase(f.optString("name").trim());
            if (uuidHit || nameHit) {
                it.remove();
                removed = true;
            }
        }
        if (!removed) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"favorite not found\"}");
        }
        saveRadioFavoritesLocked(favs);
        return HttpServer.ApiResponse.ok(radioFavoritesToJson(favs));
    }

    // -- MCP tools (XiaozhiBridge callTool switch 轉調；
    // isError＋resultText 經 SonarCenter.McpResult 帶出去。
    // self.media.search_radio/play_radio 底層的 searchRadioStations()/
    // resolveRadioStation() 拋出的 IOException/JSONException 保持原樣拋出 -
    // 沿用原本 callTool() 外層 try/catch (Exception e) 接住的做法, 這裡不吞。) --

    /** self.media.list_music 本體 (XiaozhiBridge 轉調)。 */
    public SonarCenter.McpResult mcpListMusic() {
        org.json.JSONArray arr = new org.json.JSONArray();
        for (java.io.File f : listLocalMusicFiles()) {
            arr.put(f.getName());
        }
        return SonarCenter.McpResult.ok(arr.toString());
    }

    /** self.media.play_music 本體 (XiaozhiBridge 轉調)。 */
    public SonarCenter.McpResult mcpPlayMusic(org.json.JSONObject arguments) {
        String musicName = arguments.optString("name", "");
        if (musicName.isEmpty()) {
            return SonarCenter.McpResult.missingArg("name");
        }
        java.io.File resolved = resolveLocalMusicFile(musicName);
        if (resolved == null) {
            return SonarCenter.McpResult.err("no music file found matching \"" + musicName
                    + "\" - call self.media.list_music to see available files");
        }
        playLocalMusicFile(resolved);
        return SonarCenter.McpResult.ok("now playing \"" + resolved.getName() + "\"");
    }

    /** self.media.stop_music 本體 (XiaozhiBridge 轉調)。 */
    public SonarCenter.McpResult mcpStopMusic() {
        stopLocalMusicPlayback();
        return SonarCenter.McpResult.ok("ok");
    }

    /** self.media.search_radio 本體 (XiaozhiBridge 轉調)。 */
    public SonarCenter.McpResult mcpSearchRadio(org.json.JSONObject arguments)
            throws java.io.IOException, org.json.JSONException {
        String searchQuery = arguments.optString("query", "");
        if (searchQuery.isEmpty()) {
            return SonarCenter.McpResult.missingArg("query");
        }
        java.util.List<org.json.JSONObject> found = searchRadioStations(searchQuery, RADIO_SEARCH_LIMIT);
        if (found.isEmpty()) {
            return SonarCenter.McpResult.ok("no radio stations found matching \"" + searchQuery + "\"");
        }
        org.json.JSONArray arr = new org.json.JSONArray();
        for (org.json.JSONObject s : found) {
            String country = s.optString("country");
            String label = s.optString("name")
                    + (country.isEmpty() ? "" : " (" + country + ")");
            arr.put(label);
        }
        return SonarCenter.McpResult.ok(arr.toString());
    }

    /** self.media.play_radio 本體 (XiaozhiBridge 轉調)。 */
    public SonarCenter.McpResult mcpPlayRadio(org.json.JSONObject arguments)
            throws java.io.IOException, org.json.JSONException {
        String stationName = arguments.optString("name", "");
        if (stationName.isEmpty()) {
            return SonarCenter.McpResult.missingArg("name");
        }
        org.json.JSONObject resolvedStation = resolveRadioStation(stationName);
        if (resolvedStation == null) {
            return SonarCenter.McpResult.err("no radio station found matching \"" + stationName + "\"");
        }
        playRadioStream(resolvedStation);
        return SonarCenter.McpResult.ok("now playing \"" + resolvedStation.optString("name") + "\"");
    }

    /** self.media.stop_radio 本體 (XiaozhiBridge 轉調)。 */
    public SonarCenter.McpResult mcpStopRadio() {
        stopRadioPlayback();
        return SonarCenter.McpResult.ok("ok");
    }
}


