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
     *  兩個 filler 循環都認這個旗（見 startMusicFillerActionLoop/startSharedFillerLoop），
     *  暫停期間不再觸發隨機動作；music 專用觸發（triggerMusicFillerAction）在 worker
     *  thread 播之前會再驗一次，關埋「pause 與 tick 撞車」那條罅。volatile，任一 thread 讀寫。 */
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
        // disco 關燈是全域 OFF，要叫 LedCenter 補回 pad/wifi（見 discoLedJob）。
        this.ledCenter = ledCenter;
        // 遺言機制起步：見下面 discoWatchLoop
        try {
            mainHandler.post(discoWatchLoop);
        } catch (Throwable ignore) {
        }
        // 全局 EQ 開咗的話，app 一起就要重建（effect 隨 process 死而消失）。
        try {
            synchronized (this) {
                syncGlobalEqualizerLocked();
            }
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

    /** 已經 onPrepared 的 music player（要持 this 鎖讀寫）。
     *  Android 5.x 的 native MediaPlayer 在 Preparing 狀態下調 getDuration()／
     *  getCurrentPosition()／seekTo()／pause()／start() 不會擲 exception，而是直接
     *  post MEDIA_ERROR(-38, 0)（INVALID_OPERATION）去 onError，onError 又會 release
     *  了個 player——即是「播不到、error -38」。YouTube 要經 proxy 行網絡先 prepare 完，
     *  window 很長，前端 status poll 一定撞中。所以所有 state 敏感的呼叫都要先看這個。 */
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
    /** resolve 時 YouTube 回報的歌長（ms，0＝未知）。
     *  這部機的 FFmpeg player 播 DASH fragmented m4a（沒有 sidx）時，getDuration() 只是「已經 parse 了
     *  多少個 fragment」的估算（見到 29954／59907／19969ms 這些 10 秒倍數），所以 status 用這個校正。 */
    private volatile int currentYouTubeDurationMs;
    /** 最近一次 YouTube MediaPlayer 錯誤（status 無 track 時帶出，等面板分辨「播完」與「出錯」）。 */
    private volatile String lastMusicError;
    private volatile String lastMusicErrorVideoId;

    /** 明確停止世代號：經 public stopLocalMusicPlayback() 停親（pad 94 總停鍵、
     *  audio/local_music/stop、語音/MCP stop、轉電台前清場……）即 +1；自然播完
     *  （onCompletion）與開新歌不動。audio/local_music/status 照回，給 browser
     *  play-all/random poll loop 分辨「播完」（跟住播下一首）與「被人停了」
     *  （關 mode，不接歌）。int 夠用到下次開機（每次停先 +1）。 */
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
    /** 頻譜 band 上限頻率（buildMusicSpectrumBinMap 定；算 band 中心頻率補 EQ 用）。 */
    private volatile double musicSpectrumMaxHz = 0;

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
        // Visualizer 喺呢部機攞到嘅係未過 EQ 嘅 dry 聲（per-player 同 global 都係，
        // 見下面 EQ 段註解），所以頻譜要按現行 EQ 頻響補返倍數。
        final double[][] eqCurve = spectrumEqCurve;
        final double maxHz = musicSpectrumMaxHz;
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
            double eqAmp = 1.0;
            if (eqCurve != null && maxHz > 40.0) {
                double centerHz = 40.0 * Math.pow(maxHz / 40.0, (b + 0.5) / MUSIC_SPECTRUM_BANDS);
                eqAmp = MusicEq.dbToAmp(MusicEq.interpDb(eqCurve[0], eqCurve[1], centerHz));
            }
            double scaled = peak * eqAmp * (1.0 + 1.5 * b / MUSIC_SPECTRUM_BANDS) * 1.2;
            int v = (int) Math.min(255, scaled);
            musicSpectrumBands[b] = v;
        }
        discoOnSpectrumFrame();
    }

    // -- Disco LED --------------------------------------------------
    // 🪩 播歌的時候分開跟：頭是假立體聲 VU 表（左＝低頻量，右＝高頻量，
    // 各 0-4 個，青色；真 L/R 取不到，僅單聲道混音），
    // 眼跟人聲（存在感＋樂句起頭，1-7 純隨機）。
    // 後端跑：Visualizer callback（約 10Hz）經 DirectLedController 直推燈
    // （long 常亮、光度 9 最光），全程不經 HTTP。
    // 24 格 band 真 log 均分（40Hz-16kHz）：左錶/鼓用 0-5，
    // 右錶/高頻用 10-23，眼用人聲 4-19。
    // 任何經這個 visualizer 播的東西都閃：本地/電台/小智播歌
    // 全部入同一個 visualizer（短鈴聲/TTS 不經這裡，不閃）。
    // 關開關即關頭+眼（嘴不動，留回給 TTS）；停歌就停手（callback 沒了）。
    private static final String PREF_DISCO_ENABLED = "music_disco_enabled";
    private volatile double discoBassRecentMax = 0;
    private volatile double discoHighRecentMax = 0;
    private volatile long discoLastFrameAtMs = 0;
    private volatile long discoLastPushAtMs = 0;
    private volatile long discoLastVuPushAtMs = 0;
    private volatile int discoLastMouthSpeed = -3; // 上次推出的嘴速度（-2＝關，-3＝未知即推）
    private volatile long discoMouthQuietSinceMs = 0; // 這轉靜音由幾時開始（連續靜 3 秒才真關，不要給間奏chok關）
    // pause 中：pause() 之後 audio pipeline 還有幾幀尾音，不要取來推燈
    // （否則眼會再閃、嘴會續命）。resume／播新歌即清。
    private volatile boolean discoPauseHold = false;
    private volatile long discoEyeLedAtMs = 0; // 眼上次真是轉色（cadence 用）
    private volatile int discoLastVuLeft = -1; // 上次推出的頭表左右粒數（變先再推）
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
    private static final long DISCO_EYE_CADENCE_MS = 100; // 眼拍子節奏：與頭一樣行 100ms
    private static final double DISCO_VOCAL_FLOOR = 10;
    private static final double DISCO_VOCAL_PRESENCE_RATIO = 0.35;
    private static final int DISCO_BRIGHTNESS = 9;
    private static final int DISCO_HEAD_EFFECT_MS = 300; // 見下：短命燈效，不用 MAX
    private static final int DISCO_EYE_EFFECT_MS = 500;
    // 燈效自帶過期（p7 runTime）：頭 300ms（100ms refresh 蓋過， steady state 看落無分別），
    // 眼 500ms（100ms cadence 蓋過）。為何不用 MAX：disco 每秒十幾次重寫一個永不過期
    // 的燈效，一首歌幾千個叠落去；舊驅動疑似逐個 allocation 不放，爆那下硬 hang
    // 整部機（無 ANR、adb 齊死，用的時候正常、開過之後隨時發作）。短命＋密 refresh＝
    // 穩態一樣，stall 的時候自然關不會凍結，驅動那邊亦無東西累積。

    /** Disco 開關 - prefs 持久化，預設關（與 filler 預設開不同：燈亂閃預設不著）。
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

    /** 映射共用：節奏燈（disco）單鍵 toggle。恆 true（prefs 寫入即算做了）。 */
    public synchronized boolean toggleDisco() {
        boolean next = !isDiscoEnabled();
        applyDiscoEnabled(next);
        return true;
    }

    private void applyDiscoEnabled(boolean enabled) {
        boolean was = isDiscoEnabled();
        prefs().edit().putBoolean(PREF_DISCO_ENABLED, enabled).apply();
        if (enabled) {
            discoFailStreak = 0; // 人手重開＝再給一次機會
        } else {
            if (was) discoStopsNow(); // 即停：直接碰驅動（下面排隊那 part 照做埋）。
            discoPushOff(); // 關＝頭+眼即關（正在排隊的拍會因開關已關而丟走，見下）
        }
    }

    // Disco 推燈獨立線程：Visualizer callback 只做數學＋留下最新色即走，
    // 不要在 callback thread 度做 JNI open/ioctl/close（塞住會拖累整條
    // audio pipeline）。單線程＋合併：慢的時候丟走過時拍，永遠得一個正在等。
    // 連續失敗（驅動 wedged）就自動關 disco 熔斷，不要無限 hammer。
    private final java.util.concurrent.ExecutorService discoLedExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private final Object discoLedLock = new Object();
    private boolean discoLedBusy = false;
    private int discoPendingHead = -1; // -1＝無正在等；-2＝關燈（關 disco 用）
    private int discoPendingEye = -1;
    private int discoPendingMouth = -1; // -1＝無正在等；-2＝關嘴；>=0＝呼吸速度 ms
    private int discoPendingHeadColor = -1; // 頭 VU 這轉的色＋左右 mask
    private int discoPendingHeadP3 = 0;
    private int discoPendingHeadP4 = 0;
    private boolean discoHeadPending = false;
    private int discoPendingEyeColor = -1; // 眼拍子機這轉的色＋左右 mask
    private int discoPendingEyeP3 = 0;
    private int discoPendingEyeP4 = 0;
    private boolean discoEyePending = false;
    private volatile int discoFailStreak = 0;
    // 系統燈（pad/wifi/mute）現在著不著——跟 disco 燈一起轉，不是獨立狀態機。
    private volatile boolean discoSystemLightsOn = false;
    // 想要的狀態（電平），**由嘴推**：mm>=0（有聲，嘴呼正在吸）＝著，
    // mm==-2（停歌／pause／靜 3 秒）＝關。不靠 play/stop 事件。
    private volatile boolean discoSystemLightsLevel = false;
    private static final int DISCO_FAIL_DISABLE_AT = 10;

    // -- 遺言機制 ---------------------------------------------------
    // 之前幾次 hang 機全部靠 adb/logcat 捉，一斷 USB 就什麼都無。
    // 現在 App 自己每 30 秒寫一行心跳去機身 sdcard（/mnt/internal_sd/
    // disco-watch.log），異常（熔斷、callback 停）即寫。死完 reboot 照
    // pull 得回，看最後幾行就知死前發生什麼事。~1ms 一次，不覺。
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

    /** 30 秒心跳＋stall 偵測。哪條 thread 叫都得，絕不 throw。 */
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
            // 正在播歌但 3 秒收不到 Visualizer callback＝audio pipeline 塞了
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

    /** disco watch log writer：明確 UTF-8（不跟平台預設編碼），try-with-resources 用來保證寫失敗都關 fd。 */
    private static java.io.Writer discoWatchWriter(boolean append) throws java.io.IOException {
        return new java.io.OutputStreamWriter(new java.io.FileOutputStream(DISCO_WATCH_FILE, append),
                java.nio.charset.StandardCharsets.UTF_8);
    }
    // 頭 VU 左右 0-4 個對應 mask（左 P4 正序、右 P3 反序，第 5 個留回給 wifi）
    private static final int[] DISCO_LEFT_MASK = {0, 1, 3, 7, 15};
    private static final int[] DISCO_RIGHT_MASK = {0, 16, 24, 28, 30};
    private static final int DISCO_HEAD_COLOR = 6; // 頭錶固定青色

    /** 能量轉 0-4 個：靜音 floor 以下即 0（全滅），否則按 recent 比例 1-4。 */
    private static int vuCount(double level, double recent) {
        if (recent <= 0 || level < Math.max(DISCO_SILENCE_MIN, recent * DISCO_SILENCE_RATIO)) {
            return 0;
        }
        int c = (int) Math.round(level * 4.0 / recent);
        if (c < 1) c = 1;
        if (c > 4) c = 4;
        return c;
    }

    /** 眼拍子機專用：排一轉眼燈（最新色＋左右 mask，舊拍直接蓋）。
     *  跑在 Visualizer callback thread，絕不 block。 */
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

    /** 頭 VU 專用：排一轉頭燈（青色＋左右粒數 mask，舊拍直接蓋）。
     *  跑在 Visualizer callback thread，絕不 block。 */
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

    /** 嘴專用：排一個嘴狀態（-2＝關，>=0＝呼吸速度；變先排）。與條線程做。 */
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

    /** 關 disco 專用：排一個關燈（-2），蓋過正在排隊的拍；與條線程做，不會打架。
     *  嘴都一起關（TTS 正在播的時候不關，留回給它，下次說話會自己再著）。
     *  連舊拍些 flag 一起清——不清的話 pause 那刻撞對有粒舊拍正在排隊，
     *  job 會先關後開（有快有慢就是這樣來的）。
     *  兼做所有 stop 路徑的 choke 點：嘴 shadow 一起 reset 做 -2（無 TTS
     *  先），否則下首歌有聲的時候 target(0)==shadow(0) 永遠不推，個嘴不再著。 */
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

    /** pause/stop/播完/出錯的時候立即關 disco 燈——不等短命燈效自己過期，
     *  個嘴（MAX breathing）更加不會自己關。得 disco 正在開時才動手；
     *  關了的時候些燈是人們的（音量/TTS/其他），不要碰。 */
    private void discoPushOffIfEnabled() {
        if (!isDiscoEnabled()) return;
        discoStopsNow();
        discoPushOff();
    }

    /** 即停本體：直接碰驅動，不經 disco executor 排隊——條 queue 塞住
     *  的時候排隊版會慢幾秒，直接版與 stop-all 一樣快（stop-all 都是這樣直碰）。
     *  排隊版照跟尾（清舊拍＋影子），冪等多送無害。
     *  open 間中會撞正驅動忙碌而失敗（disco 高頻 hammer 中的時候最常見），
     *  最多補 3 次（隔 50ms）——一次不得就靜靜放棄，之前嘴慢幾秒就是這樣來的。
     *  三次都不得先 log（logcat 看到，不彈使用者）。 */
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
        // pending 值：-1＝無事可做，-2＝關燈；頭 VU／眼拍子機／嘴另有 field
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
                    // 關了 disco 之後才排到／之前留下的東西，一律丟走不打
                    // （只是 -2 關燈本身行得；嘴就看下 TTS 播不正在播）。
                    if (!isDiscoEnabled()) {
                        if (h != -2) h = -1;
                        if (e != -2) e = -1;
                        hu = false;
                        eu = false;
                        if (mm != -2 || LedCenter.isMouthTtsActive()) mm = -1;
                        discoSystemLightsLevel = false;
                    }
                    // 系統燈（pad v-/v+、wifi、胸口 mute）**跟嘴**：嘴呼正在吸
                    // （mm >= 0）＝有聲 → 一起著；嘴關（mm == -2：停歌／pause／
                    // 連續靜 3 秒）→ 一起關。這個就是用戶要的「有音樂先開燈，
                    // 跟眼/頭/嘴一起著一起關」。
                    // 用嘴做訊號（電平），不用每幀有沒有頭/眼 op（會每幀閃），
                    // 亦都不靠 play/stop 事件（會自己行起／pause 漏）。
                    if (mm >= 0) discoSystemLightsLevel = true;
                    else if (mm == -2) discoSystemLightsLevel = false;
                    sysFlip = discoSystemLightsLevel != discoSystemLightsOn;
                    if (h == -1 && e == -1 && !hu && !eu && mm == -1 && !sysFlip) {
                        discoLedBusy = false;
                        return;
                    }
                }
                boolean ok;
                // 一轉齊推：一批過（一次 open），不逐個開關 fd——快三倍，
                // 中間無黑場，驅動負載都細三倍。衰一步即停，不 hammer。
                java.util.List<com.ubtechinc.alpha.hardware.DirectLedController.LedOp> ops =
                        new java.util.ArrayList<>(3);
                if (h == -2 || e == -2) {
                    // 關＝全域 OFF，一個就夠（頭眼一起清）。OFF 是「一鑊清空」，
                    // 會連 pad 14/16 與 wifi 12/13 一起清。
                    // 系統燈跟頭/眼/嘴一起關，所以這裡**不補 pad**。
                    // 重要：這裡只可以清「已套用」那個 flag，**不可以**清
                    // discoSystemLightsLevel——因為停歌排的 -2 可能還在 queue，
                    // 落一首新歌已經 want(true) 了，還照清就會將新歌個指示燈關了
                    // （實機：正在播歌 pad 不著）。要關由 stop/pause 路徑自己 want(false)。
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
                // 系統燈（pad v-/v+、wifi 紅、胸口 mute）跟頭/眼/嘴**同一個
                // batch、同一個 job** 一起著一起關（用戶要求：不要分開做）。
                // sysFlip 是電平轉換（discoSystemLightsLevel 由播歌／停歌改），
                // 不是每幀有沒有頭/眼/嘴 op——用後者會令 pad 每幀閃。
                if (sysFlip) {
                    discoSystemLightsOn = discoSystemLightsLevel;
                    ops.addAll(ledCenter.discoSystemLightsOps(discoSystemLightsOn));
                    // 胸口 mute 燈行 chest 串口（不在 /dev/led_eye batch 裡面），
                    // 但時機跟這個轉變，所以依然是「一起」。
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

    /** Disco 拍點：跑在 Visualizer callback thread（不是 main）。開關開先推燈；
     *  眼是左右拍子機（低頻一下左眼行前一格，高頻一下右眼行前一格）。絕不 throw。 */
    private void discoOnSpectrumFrame() {
        try {
            // 低／高／人聲頻段（bins 2026-10 起真 log 均分 40Hz-16k，
            // index 範圍跟住搬，覆蓋頻率與舊版一致：bass ≈40-180Hz、
            // high ≈490Hz+、vocal ≈110Hz-5.9kHz；門檻是量級數，暫不動，
            // 實機聽落不對再調，見下）。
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
            // pause 中不推（見 discoPauseHold）：尾音幀不要再點燈。
            if (discoPauseHold) return;
            // 頭：假立體聲 VU（左＝低頻粒數，右＝高頻粒數；變先推，靜音即 0/0 關）
            int left = vuCount(bass, bassRecent);
            int right = vuCount(high, highRecent);
            boolean vuChanged = left != discoLastVuLeft || right != discoLastVuRight;
            // 眼跟人聲：人聲頻段有存在感先閃——存在期間約 100ms 轉一次，
            // 樂句起頭（爆發）即閃，不必等；1-7 純隨機
            boolean vocalPresent = vocal >= Math.max(DISCO_VOCAL_FLOOR, vocalRecent * DISCO_VOCAL_PRESENCE_RATIO);
            boolean vocalAttack = vocal - vocalPrev >= Math.max(DISCO_ONSET_MIN, vocalRecent * DISCO_ONSET_RATIO);
            boolean eyeFire = vocalPresent
                    && (vocalAttack || now - discoEyeLedAtMs >= DISCO_EYE_CADENCE_MS);
            // 分開推出：眼 100ms 閘，頭 VU 100ms 閘（不要 hammer 驅動）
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
            // 嘴：每幀計一次，有聲即最快呼吸（speed 0，與 TTS 一樣），
            // 變先推（不是每幀 hammer 驅動）；連續靜音 3 秒才真關
            // （不要給間奏／小聲位 chok 關）；TTS 正在播的時候讓路不動（它把聲要個嘴）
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
     *  （bins log 均分，每格等闊；舊版 frac 誤寫 (b/24)^2，低頻塞了 7 格在
     *  60Hz 以下，顯示＋disco 低頻解像全歪，2026-10 改回真 log）。
     *  上限 16k（不是 Nyquist）是為了包埋 EQ 最高 band（14kHz）；取樣率低過
     *  32k 的時候自動按回 Nyquist，有多少用多少。 */
    private void buildMusicSpectrumBinMap(int samplingRate, int binCount) {
        if (samplingRate <= 0 || binCount <= 0) return;
        double minFreq = 40.0;
        double maxFreq = Math.min(16000.0, samplingRate / 2.0);
        musicSpectrumMaxHz = maxFreq;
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
        android.media.audiofx.Visualizer v = null;
        try {
            v = new android.media.audiofx.Visualizer(mp.getAudioSessionId());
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
                    // 全速（約 20Hz／50ms）：愛情蝙蝠俠是鼓機，平均 200ms 一下 kick，
                    // 半速（10Hz）會 alias 到半拍兼相位亂跳，看落就是跟不準。
                    android.media.audiofx.Visualizer.getMaxCaptureRate(),
                    false /* 波形 */, true /* FFT 頻譜 */);
            v.setEnabled(true);
            musicVisualizer = v;
        } catch (Throwable t) {
            // Visualizer 這個 effect 一樣不保證每台機器都有 - 沒有就沒有 spectrum 顯示,
            // 不要因此拖累整首歌播不了。
            Log.w(TAG, "Visualizer unavailable on this device", t);
            releaseEffectQuietly(v); // 建立咗但 setCaptureSize／setEnabled 失敗：唔 release 會佔住 effect slot
            musicVisualizer = null;
        }
    }

    private void releaseMusicVisualizerLocked() {
        if (musicVisualizer != null) {
            releaseEffectQuietly(musicVisualizer);
            musicVisualizer = null;
        }
        java.util.Arrays.fill(musicSpectrumBands, 0);
    }

    // -- Music Equalizer --------------------------------------
    // android.media.audiofx.Equalizer 綁 currentMusicPlayer／currentRadioPlayer
    // 的 audio session，生命週期與 Visualizer 完全同步（上面 2 處 setup、
    // 6 處 release 已勾，本地＋電台共用同一套）。
    // 預設關（flat 無驚喜）；開關＋preset＋自定 levels 經 prefs 持久化，
    // 下首歌／切本地↔電台自動重套。部機 band 數不假設是 5（preset 表經
    // MusicEq resample；單測見 MusicEqTest）。
    private static final String PREF_EQ_ENABLED = "music_eq_enabled";
    private static final String PREF_EQ_PRESET = "music_eq_preset";
    private static final String PREF_EQ_LEVELS = "music_eq_levels"; // 自定 mB csv
    private volatile android.media.audiofx.Equalizer musicEqualizer;
    /** 部機 EQ caps（band 數／中心頻率／範圍）快取：讀過一次 live Equalizer 就記住；
     *  未播歌時直接用 cache／5-band 參考值，唔可以為咗問 caps 每次 new Equalizer(0,0)
     *  ——呢部機重複建立／釋放 session 0 effect 會慢成秒，嚴重時會塞住 audio HAL。 */
    private volatile EqCaps cachedEqCaps;
    /** latch：setup 證實過部機無 EQ 就以後都報 unsupported，不必每首歌試一次。 */
    private volatile boolean eqUnsupported = false;
    /** 連續 setup 失敗次數：達 3 次先 latch eqUnsupported（單次 transient 失敗唔可以永久停用 EQ）。 */
    private int eqSetupFailures = 0;

    /** Equalizer（AudioEffect 子類）：setEnabled 拋咗都要 release，否則 native effect 洩漏。 */
    private static void releaseEffectQuietly(android.media.audiofx.AudioEffect e) {
        if (e == null) return;
        try { e.setEnabled(false); } catch (Exception ignored) { }
        try { e.release(); } catch (Exception ignored) { }
    }

    /** Visualizer 喺 Android SDK 唔係 AudioEffect 子類（冇繼承關係），要獨立 overload。 */
    private static void releaseEffectQuietly(android.media.audiofx.Visualizer v) {
        if (v == null) return;
        try { v.setEnabled(false); } catch (Exception ignored) { }
        try { v.release(); } catch (Exception ignored) { }
    }

    // -- Global EQ（影響整部機所有聲音，不止音樂播放器）-----------
    // Equalizer(0, 0)＝session 0＝global output mix，TTS／鈴聲／動作音效／
    // 其他 app 都經過。不過呢部機嘅 session 0 EQ 唔會過落 MediaPlayer 聲
    // （offload／HAL 只做 per-stream），所以 global 開住時音樂照樣要 per-player
    // EQ 先有聲：global 只負責其它聲音，per-player 確保音樂一定生效。
    // 注意：Visualizer 綁 player session，喺呢部機拎到嘅係未過 EQ 嘅 dry 聲
    // （per-player 都一樣），所以無論 global 開定關，updateMusicSpectrumFromFft
    // 都會按現行 EQ 頻響（MusicEq.interpDb 近似）逐 band 乘返倍數，令頻譜
    // （同跟頻譜嘅 disco 燈）反映 EQ。
    // 預設關（影響範圍大，要用戶自己開）；effect 隨 process 消失，
    // 所以 constructor 要重建。
    private static final String PREF_EQ_GLOBAL = "music_eq_global";
    private volatile android.media.audiofx.Equalizer globalEqualizer;
    /** 頻譜顯示用嘅 EQ 頻響快照 {中心頻率 Hz[], 各 band dB[]}；null＝唔補償。
     *  有 per-player EQ 就影 per-player（音樂實際聽到嗰條），冇才影 global。
     *  單一 volatile 免讀到一半新一半舊。 */
    private volatile double[][] spectrumEqCurve;

    private void snapshotSpectrumEqCurve(android.media.audiofx.Equalizer eq, boolean enabled) {
        if (!enabled || eq == null) { spectrumEqCurve = null; return; }
        try {
            short n = eq.getNumberOfBands();
            double[] f = new double[n];
            double[] d = new double[n];
            for (short b = 0; b < n; b++) {
                f[b] = eq.getCenterFreq(b) / 1000.0; // mHz -> Hz
                d[b] = eq.getBandLevel(b) / 100.0;   // mB -> dB
            }
            spectrumEqCurve = new double[][] { f, d };
        } catch (Throwable t) {
            spectrumEqCurve = null;
        }
    }

    /** 重影頻譜補償曲線（呼叫方要持 this 鎖）：音樂行 per-player 優先，
     *  未播歌／冇 per-player 才用 global。 */
    private void refreshSpectrumEqCurveLocked() {
        android.media.audiofx.Equalizer eq =
                musicEqualizer != null ? musicEqualizer : globalEqualizer;
        snapshotSpectrumEqCurve(eq, isEqEnabled());
    }

    private boolean isEqGlobal() {
        try {
            return prefs().getBoolean(PREF_EQ_GLOBAL, false);
        } catch (Throwable ignore) {
            return false;
        }
    }

    private void releaseGlobalEqualizerLocked() {
        android.media.audiofx.Equalizer g = globalEqualizer;
        globalEqualizer = null;
        releaseEffectQuietly(g);
        // 音樂嗰條 per-player 仍在就照用它的曲線；兩條都冇才清空。
        refreshSpectrumEqCurveLocked();
    }

    /** 按 prefs 建立／更新 global EQ。回 true＝global EQ 已建立；false＝未開或部機唔支援
     *  （唔會 latch eqUnsupported：session 0 失敗唔代表 per-player 都失敗，由 caller fallback）。
     *  注意：global 只影響 session 0 的聲音；音樂一律另有 per-player EQ（見
     *  setupMusicEqualizerLocked），唔會因為呢度成敗而冇 EQ。 */
    private boolean syncGlobalEqualizerLocked() {
        if (!isEqGlobal() || eqUnsupported) {
            releaseGlobalEqualizerLocked();
            return false;
        }
        android.media.audiofx.Equalizer eq = globalEqualizer;
        boolean created = false;
        try {
            if (eq == null) {
                eq = new android.media.audiofx.Equalizer(0, 0);
                created = true;
            }
            applyEqSettingsLocked(eq);
            boolean on = isEqEnabled();
            eq.setEnabled(on);
            globalEqualizer = eq;
            if (cachedEqCaps == null) liveEqCaps();
            refreshSpectrumEqCurveLocked();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Global equalizer unavailable on this device", t);
            if (created && eq != null) {
                try { eq.release(); } catch (Exception ignored) {}
            }
            releaseGlobalEqualizerLocked();
            return false;
        }
    }

    /** 而家音樂／UI 對住嘅 EQ：per-player 優先（音樂實際聽到嗰條，band 數／範圍
     *  同 UI 曲線一致），冇才用 global。 */
    private android.media.audiofx.Equalizer activeEq() {
        android.media.audiofx.Equalizer m = musicEqualizer;
        return m != null ? m : globalEqualizer;
    }

    private boolean isEqEnabled() {
        try {
            // 預設開（用戶定案：無開關，一開就是標準 preset；要關經 API）。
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
        // global 開住都要繼續保持 session 0 effect（TTS／鈴聲等），但音樂唔可以
        // 靠它：呢部機 session 0 EQ 唔會過落 MediaPlayer，只靠 global 會變咗
        // 開 global 之後音樂完全無 EQ。所以下面照掛 per-player。
        if (isEqGlobal()) syncGlobalEqualizerLocked();
        if (eqUnsupported || mp == null) return;
        int session;
        try {
            session = mp.getAudioSessionId();
        } catch (IllegalStateException released) {
            return; // player 已 release：唔係「機唔支援 EQ」，唔好 latch
        }
        android.media.audiofx.Equalizer eq = null;
        try {
            eq = new android.media.audiofx.Equalizer(0, session);
            applyEqSettingsLocked(eq);
            eq.setEnabled(isEqEnabled());
            musicEqualizer = eq;
            eqSetupFailures = 0;
            liveEqCaps();
            refreshSpectrumEqCurveLocked();
        } catch (Throwable t) {
            // 與 Visualizer 一樣：effect 不保證每台機都有，無就無 EQ，不要拖累播歌。
            Log.w(TAG, "Equalizer unavailable on this device (failure " + (eqSetupFailures + 1) + ")", t);
            releaseEffectQuietly(eq);
            musicEqualizer = null;
            if (++eqSetupFailures >= 3) eqUnsupported = true;
            refreshSpectrumEqCurveLocked();
        }
    }

    private void releaseMusicEqualizerLocked() {
        if (musicEqualizer != null) {
            releaseEffectQuietly(musicEqualizer);
            musicEqualizer = null;
        }
        // global 仍在就轉用它的曲線（音樂停了但 global 照影響其它聲音）。
        refreshSpectrumEqCurveLocked();
    }

    /** 按 prefs（preset／custom levels）寫入全部 bands，逐 band clamp 落 device range。 */
    private void applyEqSettingsLocked(android.media.audiofx.Equalizer eq) {
        short nBands = eq.getNumberOfBands();
        int[] mb = resolveEqLevelsMb(nBands);
        short[] range = eq.getBandLevelRange(); // {min,max} mB：一次問完，不要逐 band 問
        for (short b = 0; b < nBands; b++) {
            eq.setBandLevel(b, (short) MusicEq.clampMb(mb[b], range[0], range[1]));
        }
    }

    private int[] resolveEqLevelsMb(short nBands) {
        String preset = eqPreset();
        if (MusicEq.CUSTOM.equals(preset)) {
            try {
                String csv = prefs().getString(PREF_EQ_LEVELS, "");
                int[] saved = MusicEq.parseLevelsMb(csv, 1, 16);
                // global（session 0）同 per-player 嘅 band 數可能唔同：數目唔啱
                // 照比例 resample，不要靜靜跌落 normal。
                return saved.length == nBands ? saved : MusicEq.resampleDb(saved, nBands);
            } catch (Throwable ignore) {
                // 自定值壞／數目不對（換過機／band 數變）即跌落 normal，不要不出聲。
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
        short[] range = eq.getBandLevelRange(); // {min,max} mB：一次問完，不要逐 band 問
        for (short b = 0; b < c.bands; b++) {
            c.freqMHz[b] = eq.getCenterFreq(b);
            c.minMb[b] = range[0];
            c.maxMb[b] = range[1];
        }
        return c;
    }

    /** 5-band 參考 caps（與 MusicEq 註解一致：60／230／910／3600／14000Hz、±1500mB）。
     *  未播歌／未讀過真機 caps 時用，唔使 create Equalizer。 */
    private static EqCaps defaultEqCaps() {
        EqCaps c = new EqCaps();
        c.bands = 5;
        c.freqMHz = new int[] { 60000, 230000, 910000, 3600000, 14000000 };
        c.minMb = new short[] { -1500, -1500, -1500, -1500, -1500 };
        c.maxMb = new short[] { 1500, 1500, 1500, 1500, 1500 };
        return c;
    }

    private EqCaps liveEqCaps() {
        android.media.audiofx.Equalizer eq = activeEq();
        if (eq == null) return null;
        try {
            EqCaps c = readEqCaps(eq);
            if (c != null && c.bands > 0) {
                cachedEqCaps = c;
                return c;
            }
            return null;
        } catch (Throwable ignore) {
            return null;
        }
    }

    /** 目前 EQ caps：有 live Equalizer 就讀真機並更新 cache；未播歌／冇 effect 就用
     *  cache，未見過就用 5-band 參考值。絕對唔會為咗問 caps 而 create Equalizer
     *  ——每次 eq/get／eq/set 都 new 一個 session 0 effect 係之前切 preset 慢成秒嘅元兇。 */
    private EqCaps eqCaps() {
        EqCaps live = liveEqCaps();
        if (live != null) return live;
        EqCaps cached = cachedEqCaps;
        if (cached != null) return cached;
        EqCaps def = defaultEqCaps();
        cachedEqCaps = def;
        return def;
    }

    private int[] liveEqLevels(EqCaps caps) {
        android.media.audiofx.Equalizer eq = activeEq();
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
        sb.append("\"global\":").append(isEqGlobal()).append(",");
        sb.append("\"globalActive\":").append(globalEqualizer != null).append(",");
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
        EqCaps caps = eqCaps();
        int[] levels = liveEqLevels(caps);
        if (levels == null && caps != null) {
            try { levels = resolveEqLevelsMb(caps.bands); } catch (Throwable ignore) { levels = null; }
        }
        return HttpServer.ApiResponse.ok(eqJson(caps, levels, null));
    }

    public HttpServer.ApiResponse musicEqSet(Map<String, String> query) {
        boolean enabled = ApiValidator.optionalBoolean(query, "enabled", isEqEnabled());
        boolean globalMode = ApiValidator.optionalBoolean(query, "global", isEqGlobal());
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
            // live band 數已知即驗數目（未播就用 cache／預設 5-band；不為此 create effect）。
            EqCaps caps = eqCaps();
            if (caps != null && lv.length != caps.bands) {
                throw new IllegalArgumentException("parameter 'levels' must have " + caps.bands
                        + " values on this device, got: " + lv.length);
            }
            levelsCsv = levelsParam.trim();
            preset = MusicEq.CUSTOM; // 推過桿即轉 custom（同一般 EQ app 一致）。
        }
        android.content.SharedPreferences.Editor prefEd = prefs().edit();
        prefEd.putBoolean(PREF_EQ_ENABLED, enabled);
        prefEd.putBoolean(PREF_EQ_GLOBAL, globalMode);
        prefEd.putString(PREF_EQ_PRESET, preset);
        if (levelsCsv != null) prefEd.putString(PREF_EQ_LEVELS, levelsCsv);
        prefEd.apply();
        // 正在播即時套（未播就下首 setup 自動套，不必等）。
        boolean applied = false;
        synchronized (this) {
            boolean globalApplied = false;
            if (globalMode) {
                // session 0：令 TTS／鈴聲／動作音效／其他 app 都跟 EQ。
                globalApplied = syncGlobalEqualizerLocked();
            } else {
                releaseGlobalEqualizerLocked();
            }
            // 音樂永遠行 per-player：呢部機 session 0 EQ 唔會過落 MediaPlayer，
            // global 開住時如果釋放 per-player，音樂就會完全無 EQ（用家實測）。
            if (musicEqualizer == null) {
                android.media.MediaPlayer mp = preparedMusicPlayer != null
                        ? preparedMusicPlayer : currentRadioPlayer;
                if (mp != null) setupMusicEqualizerLocked(mp);
            }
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
            // 未播歌（冇 per-player）但 global 已建立，都算套咗。
            if (!applied && globalApplied) applied = true;
            refreshSpectrumEqCurveLocked();
        }
        EqCaps caps = eqCaps();
        int[] levels = liveEqLevels(caps);
        if (levels == null && caps != null) {
            try { levels = resolveEqLevelsMb(caps.bands); } catch (Throwable ignore) { levels = null; }
        }
        return HttpServer.ApiResponse.ok(eqJson(caps, levels, applied));
    }

    /** 列出 LOCAL_MUSIC_DIR 直接底下所有可播放的音訊檔（不遞迴——讓這個由人手
     * 動管理的小資料夾保持可預測，而不是悄悄納入埋在子資料夾中的檔案）。僅依
     * 副檔名過濾（見 LOCAL_MUSIC_EXTENSIONS），因為對手動複製的資料夾，API
     * 22 上無法保證有 MediaStore 索引。若資料夾不存在或不可讀，回傳空清單
     * （絕不回傳 null）——呼叫端必須將其視為正常的「沒有音樂」情況，而非錯誤。
     * 依檔名排序，使各次呼叫的順序穩定、可預測（否則目錄列出順序取決於檔案系
     * 統）。 */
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

    /** 將人類提供的歌名／查詢解析為 LOCAL_MUSIC_DIR 中的實際檔案——沿用
     * resolveActionId() 的三層比對（含副檔名的完整檔名、再來是不含副檔名的檔
     * 名完全比對、最後是任一方向的子字串），讓小智 LLM 只需說出歌曲的（大約）
     * 名稱，而不必知道確切的磁碟檔名／副檔名。若沒有足夠接近的符合項則回傳
     * null，與 resolveActionId() 相同，秉持「不要亂猜」的原則。 */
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
     *  用戶隨時在 UI 切換，不必重播。映射事件共用讀態（public 純讀，寫經
     *  fillerActionSet／toggleFillerAction）。 */
    public boolean isMusicFillerActionEnabled() {
        return prefs().getBoolean(PREF_MUSIC_FILLER_ACTION_ENABLED, true);
    }

    /** 啟動「播歌期間不斷動隨機動作」的循環 - 每 MUSIC_FILLER_ACTION_INTERVAL_MS 觸發一次，
     *  再重新 schedule 自己，直到 boundPlayer 不再是 currentMusicPlayer（播完／被停／被取代）
     *  或用戶暫停。用 mainHandler.postDelayed 排程，不會阻塞主線程；真正動作播放在獨立 thread。 */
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
     *  只停本地循環，共用循環由呼叫方按電台狀態決定（stop 時經 stopSharedFillerLoopIfIdle，
     *  pause 時電台播重要留回共用循環給電台）。 */
    private void stopMusicFillerActionLoop() {
        if (musicFillerActionLoop != null) {
            mainHandler.removeCallbacks(musicFillerActionLoop);
            musicFillerActionLoop = null;
        }
    }

    // 共用隨機動作循環 — 本地與電台共用同一開關與同一節奏，兩者任一在播即觸發。
    // 本地暫停（localMusicPaused）不算「在播」：只是本地正在播（無暫停）或電台正在播時才觸發，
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
                    // 只本地在播先用可取消版（pause 與 tick 撞車都不會播）；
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
     *  無人收，process 不死的時候一直漏（特別是 disco executor 條 thread）。 */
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
            releaseGlobalEqualizerLocked();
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

    /** 播放本地音樂檔——與 playRingtoneUri() 的 STREAM_MUSIC／prepareAsync()／
     * 自動釋放結構相同，另外獨立出來，使其中一條播放路徑的變動不會影響另一條。
     * 會先停止先前正在播放的本地音樂曲目。
     *
     *  隨機動作循環在 onPrepared（真正 start() 之後）先啟動，而不是 prepareAsync() 一發出就做：
     *  播不到的檔案（損壞）不應該先動了動作，「動作」要與「真是有歌聲」同步。 */
    public synchronized void playLocalMusicFile(java.io.File file) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return; // 低電量鎖
        localMusicPaused = false; // 新歌：上首 pause 的旗即清，循環照起
        discoPauseHold = false; // 新歌：上首 pause 的 hold 即清，幀到即推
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
                // 主線程回調：要與 stop／release（工作線程持鎖）互斥，否則可能對一部剛被
                // release 的 player 起 Visualizer／Equalizer 而漏了（*Locked helper 本身要求持鎖）。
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
            // 起不到那部 player 要即 release——不是會漏一個 MediaPlayer
            // 與它個 audio session（Visualizer 綁錯 session 會全部靜）。
            // 注意：這裡不動 currentMusicPlayer（它還是舊那部/null），
            // 只放了這部新起不到的。
            if (player != null) {
                try {
                    player.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 播放 YouTube Music 解析出來的 loopback proxy URL（見 YouTubeMusicController）。
     * 刻意重用 currentMusicPlayer，而不是另開一個 player：音樂 tab 的
     * status／seek／pause／resume／spectrum／EQ／隨機動作全部照用同一套。
     * 返回 true = prepareAsync 已發出；false = URL 空或 MediaPlayer 起不到。
     */
    public synchronized boolean playYouTubeStream(String url, String title, String videoId) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return false; // 低電量鎖
        return playYouTubeStream(url, title, videoId, 0);
    }

    /** @param durationSeconds resolve 時取到的歌長（秒，0＝未知），用來校正 FFmpeg player 偏短的 getDuration()。 */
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
            if (url.startsWith("http")) NetLog.out("youtube-play", url); // 本機檔案路徑不是網絡請求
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
                    // 只記「現在正在播那部」的錯：舊 player 的遲來 callback 不可以賴到新歌頭上。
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
        localMusicPaused = false; // stop 即乾淨狀態，下首歌由頭來過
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
        localMusicPaused = false; // 自然播完／出錯：不是暫停，不留旗
        stopMusicFillerActionLoop();
        stopSharedFillerLoopIfIdle();
        discoPushOffIfEnabled();
        // 播完／出錯：如果是「現在正在播那部」先關指示燈。舊 player 的 callback
        // 不可以關了新歌的燈。
        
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
    /** 上次播過的電台（停了都留下，radio_toggle 重播用；每次成功開播即覆蓋）。 */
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
                synchronized (AudioCenter.this) { // 理由與 playLocalMusicFile 的 onPrepared
                    if (currentRadioPlayer != mp) return; // 已被停止／取代
                    mp.start();
                    // 共用頻譜/隨機動作 — 與本地音樂同一套
                    setupMusicVisualizerLocked(mp);
                    setupMusicEqualizerLocked(mp);
                    startSharedFillerLoop();
                }
            });
            player.setOnCompletionListener(mp -> {
                // 串流多數無限，但有限長度/轉址 EOS 會走到這裡——
                // 之前無 completion，清不到 player＋頻譜＋disco 燈（嘴無限呼吸留下）。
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
            // 起不到／setDataSource 炒：currentRadioPlayer 可能已經指向這部
            // 爛 player（上面賦值了），不清的話下次轉台／stop 會撞到個死 reference。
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
     *  （本地沒在播先）放共用頻譜、關 disco 燈、停 filler（與 releaseDoneMusicPlayerLocked 對稱）。 */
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

    /** 本地音樂專用觸發：與 triggerRandomFillerAction 一樣開獨立 thread 播隨機動作，
     *  但播之前（resolve 後、play 前各驗一次 localMusicPaused）——關埋「filler tick
     *  與用戶按 pause 撞車，中間先排到的動作在站直之後又播回出來」那條罅。
     *  電台/TTS 共用那條 triggerRandomFillerAction 不用這個（電台無暫停概念）。 */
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
            java.io.File dest;
            // 避免撞名覆蓋另一首已經存在的歌 - 自動加 " (2)"/" (3)" 這類尾綴,
            // 和瀏覽器下載檔案撞名那種做法一致, 用戶預期不會「悄悄蓋掉舊檔」。
            // 兩個同名上載並發時，兩邊都見到「未存在」會揀同一個 dest（同一個 .part 互相踩）：
            // 揀名同「登記為進行中」要喺同一把鎖內完成，完成／失敗後先釋放。
            synchronized (UPLOAD_IN_FLIGHT) {
                dest = uniqueFileFor(new java.io.File(LOCAL_MUSIC_DIR, safeName), UPLOAD_IN_FLIGHT);
                UPLOAD_IN_FLIGHT.add(dest.getName());
            }
            try {
                return finishMusicUpload(dest, body);
            } finally {
                synchronized (UPLOAD_IN_FLIGHT) { UPLOAD_IN_FLIGHT.remove(dest.getName()); }
            }
        } catch (Exception e) {
            Log.w(TAG, "Music upload failed for " + safeName, e);
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"" + MainActivity.jsonSafe(String.valueOf(e.getMessage())) + "\"}");
        }
    }

    /** 正在寫入嘅上載目標檔名（要持自己嘅鎖讀寫）。 */
    private static final java.util.Set<String> UPLOAD_IN_FLIGHT = new java.util.HashSet<String>();

    private HttpServer.ApiResponse finishMusicUpload(java.io.File dest, byte[] body) throws java.io.IOException {
        {
            // 先寫 .part（不在 LOCAL_MUSIC_EXTENSIONS，不會出現在歌單），成功先 rename：
            // 寫到一半失敗（磁碟滿／斷線）不會留下一首殘缺的「歌」。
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
        return uniqueFileFor(candidate, java.util.Collections.<String>emptySet());
    }

    /** 同上，但亦避開 reserved（其他並發上載已揀咗、仍未寫完嘅檔名）。 */
    static java.io.File uniqueFileFor(java.io.File candidate, java.util.Set<String> reserved) {
        if (!candidate.exists() && !reserved.contains(candidate.getName())) return candidate;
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
        } while (next.exists() || reserved.contains(next.getName()));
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

    /** 下載檔名尾巴嘅 [videoId] 標記（YouTubeMusicController 靠佢認「已下載」）；改名要保留。 */
    private static final java.util.regex.Pattern VIDEO_ID_MARKER =
            java.util.regex.Pattern.compile("\\[([A-Za-z0-9_-]{11})\\]\\.[A-Za-z0-9]+$");

    /** 呢個本地檔而家係咪正由 MediaPlayer 開住（改名／刪除前都要擋：開住嘅檔唔好郁）。 */
    private synchronized boolean isLocalTrackPlaying(String fileName) {
        return currentMusicPlayer != null && "local".equals(currentMusicSource)
                && fileName.equals(currentMusicTrackName);
    }

    /** 本地音樂改名（音樂 tab 嘅 ✏️ 掣）：name＝現有檔名（含副檔名，要完全相同，唔做模糊比對——
     *  改錯檔比播錯歌嚴重得多），new_name＝新檔名。規則：
     *  1) 新檔名只取最後一截（沿用 sanitizeUploadFilename，剝走路徑分隔符），唔准空、唔准以「.」開頭、
     *     唔准有控制字元、最長 200 字元；
     *  2) 副檔名：新檔名冇副檔名（或尾段唔係支援嘅音訊副檔名，例如「Song v2.0」）就自動補返原本副檔名；
     *     帶咗支援嘅副檔名就必須同原本一樣（改副檔名唔會轉檔，只會令檔案騙人）；
     *  3) 原檔名尾有 [videoId] 標記而新檔名冇同一個標記，自動喺副檔名前補返，否則「已下載」清單會認唔到呢首；
     *  4) 唔會覆蓋：新檔名已存在即報錯（同上載嗰種自動加 (2) 唔同——改名係用戶明確指定名）；
     *  5) 正在播放嗰首唔准改（MediaPlayer 仲開住個檔），要先停。 */
    public HttpServer.ApiResponse localMusicRename(Map<String, String> query) {
        String oldName = ApiValidator.require(query, "name");
        String rawNew = ApiValidator.require(query, "new_name");
        java.io.File src = null;
        for (java.io.File f : listLocalMusicFiles()) {
            if (f.getName().equals(oldName)) { src = f; break; }
        }
        if (src == null) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"file not found\"}");
        }
        String safe = sanitizeUploadFilename(rawNew);
        if (safe.isEmpty() || safe.startsWith(".") || safe.length() > 200) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"invalid file name\"}");
        }
        for (int i = 0; i < safe.length(); i++) {
            if (safe.charAt(i) < 0x20) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"invalid file name\"}");
            }
        }
        int oldDot = oldName.lastIndexOf('.');
        String oldExt = oldDot >= 0 ? oldName.substring(oldDot + 1).toLowerCase(java.util.Locale.US) : "";
        int dot = safe.lastIndexOf('.');
        String newExt = dot >= 0 && dot < safe.length() - 1
                ? safe.substring(dot + 1).toLowerCase(java.util.Locale.US) : "";
        if (LOCAL_MUSIC_EXTENSIONS.contains(newExt)) {
            if (!newExt.equals(oldExt)) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"cannot change file extension\"}");
            }
        } else {
            safe = safe + oldName.substring(oldDot); // 只打咗歌名：補返原本副檔名（含「.」）
        }
        java.util.regex.Matcher oldMarker = VIDEO_ID_MARKER.matcher(oldName);
        if (oldMarker.find()) {
            String tag = "[" + oldMarker.group(1) + "]";
            java.util.regex.Matcher newMarker = VIDEO_ID_MARKER.matcher(safe);
            if (!(newMarker.find() && newMarker.group(1).equals(oldMarker.group(1)))) {
                String base = stripExtension(safe).trim();
                safe = base + " " + tag + safe.substring(safe.lastIndexOf('.'));
            }
        }
        if (safe.equals(oldName)) {
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"name\":\""
                    + MainActivity.jsonSafe(safe) + "\",\"unchanged\":true}");
        }
        if (isLocalTrackPlaying(oldName)) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"file is playing, stop it first\"}");
        }
        java.io.File dest = new java.io.File(LOCAL_MUSIC_DIR, safe);
        // 只差大細寫（改 "a.mp3" → "A.mp3"）喺大小寫不分嘅檔案系統上 dest.exists() 會指返自己，唔當撞名。
        if (!safe.equalsIgnoreCase(oldName) && dest.exists()) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"a file with that name already exists\"}");
        }
        if (!src.renameTo(dest)) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"rename failed\"}");
        }
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"name\":\"" + MainActivity.jsonSafe(safe)
                + "\",\"oldName\":\"" + MainActivity.jsonSafe(oldName) + "\"}");
    }

    /** 本地音樂刪除（音樂 tab 嘅 🗑️ 掣，前端會先確認）：name＝現有檔名（含副檔名，要完全相同，
     *  唔做模糊比對——刪錯檔冇得返轉頭）。只會刪 listLocalMusicFiles() 見到嘅檔（LOCAL_MUSIC_DIR
     *  直接底下、副檔名喺 LOCAL_MUSIC_EXTENSIONS），所以唔會郁到其他檔案或子資料夾；正在播放嗰首唔准刪，
     *  要先停。 */
    public HttpServer.ApiResponse localMusicDelete(Map<String, String> query) {
        String name = ApiValidator.require(query, "name");
        java.io.File target = null;
        for (java.io.File f : listLocalMusicFiles()) {
            if (f.getName().equals(name)) { target = f; break; }
        }
        if (target == null) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"file not found\"}");
        }
        if (isLocalTrackPlaying(name)) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"file is playing, stop it first\"}");
        }
        if (!target.delete()) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"delete failed\"}");
        }
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"deleted\":\"" + MainActivity.jsonSafe(name) + "\"}");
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
            // prepareAsync() 未完成那段窗口絕對不可以調這幾個 getter：native 層不會擲
            // exception，而是 post MEDIA_ERROR(-38,0) 去 onError，個 player 立即被 release。
            // 所以未 prepared 就直接用預設值 0/false，不要碰 MediaPlayer。
            if (isMusicPlayerReadyLocked(mp)) {
                try {
                    playing = mp.isPlaying();
                    pos = mp.getCurrentPosition();
                    dur = mp.getDuration();
                } catch (Exception e) {
                    // 已 release／無效：當沒有資料。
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

    // -- 媒體音量：STREAM_MUSIC，與 +/- 手勢按鈕及對講機／TTS 播放所使用的是
    // 同一個串流（見 MainActivity
    // registerGestureController()/startVolumeRepeat()）——因此這個滑桿與實體
    // +/- 觸控板彼此保持同步。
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

    /** 語音 FUNCTION 共用：行一格系統音量（與頭頂 +/- pad 的 stepVolume 與語義，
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

    /** 在已排序歌單中找 currentMusicTrackName 下標，找不到回 -1。 */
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
    // 就從那裡繼續, 不用從頭播放。暫停語義與「⏹ 全部停止」的動作部分看齊：
    // 停 filler 循環＋截停兼播回位動作站回直；resume 先重啟循環再動。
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
                // pause 即關燈（不等過期，個嘴不會自己關），兼 hold 住尾音幀不要再推。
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
                discoPauseHold = false; // resume：有聲第一幀即推回
            } catch (Exception e) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\""
                        + MainActivity.jsonSafe(String.valueOf(e.getMessage())) + "\"}");
            }
            resumeMusicFillerLocked();
        }
        return HttpServer.ApiResponse.okTrue();
    }

    /** pause 共用段（要持有 this 鎖）：先立 localMusicPaused 旗，停本地循環，
     *  電台無播先停埋共用循環（電台播重要留回給電台）。in-flight 的 tick/worker
     *  見旗即收，不會再觸發新動作。 */
    private void pauseMusicFillerLocked() {
        localMusicPaused = true;
        stopMusicFillerActionLoop();
        if (currentRadioPlayer == null) {
            stopSharedFillerLoop();
        }
    }

    /** resume 共用段（要持有 this 鎖）：只是之前 pause 過先重啟循環（不是會疊多條
     *  loop 一起 tick），立即動一下，再排定時循環。 */
    private void resumeMusicFillerLocked() {
        if (!localMusicPaused) return;
        localMusicPaused = false;
        startMusicFillerActionLoop(currentMusicPlayer);
        startSharedFillerLoop();
        if (isMusicFillerActionEnabled()) {
            triggerMusicFillerAction();
        }
    }

    /** pause 後截停兼播回位動作站回直 — 與「⏹ 全部停止」的 action/stop 與語義
     *  （見 ActionDirect.stopActionWithRecovery），fire-and-forget，失敗不影響 pause 回 ok。 */
    private void stopPausedMusicAction() {
        try {
            actionDirect.stopActionWithRecovery();
        } catch (Throwable t) {
            Log.w(TAG, "localMusicPause stopAction failed", t);
        }
    }

    /** GamepadCenter／手柄映射共用：有載入即暫停（與 localMusicPause 與語義，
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

    /** GamepadCenter／手柄映射共用：正在播正在不（MediaPlayer.isPlaying），
     *  任意線程可調（music_toggle 用）。 */
    public synchronized boolean isLocalMusicPlayingNow() {
        try {
            return isMusicPlayerReadyLocked(currentMusicPlayer) && currentMusicPlayer.isPlaying();
        } catch (Throwable t) {
            return false;
        }
    }

    /** GamepadCenter／手柄映射共用：有載入即繼續（與 localMusicResume 與語義，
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

    /** 映射共用：播歌隨機動作單鍵 toggle。恆 true（prefs 寫入即算做了）。 */
    public synchronized boolean toggleFillerAction() {
        boolean next = !isMusicFillerActionEnabled();
        prefs().edit().putBoolean(PREF_MUSIC_FILLER_ACTION_ENABLED, next).apply();
        return true;
    }

    /** 映射共用：EQ preset 單鍵 toggle（已是該 preset 即回 normal，否則切過去＋開）。 */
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

    /** 映射共用：播收藏電台（先按 stationuuid，不對再按 name 大小寫無關找；
     *  找不到回 false）。播到即順手記下做上次電台（radio_toggle 重播用）。 */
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
    // 內部會打網路, 和 MCP tool 那邊不與 (那邊有外層 try/catch(Exception)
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

    /** 映射共用：電台單鍵 toggle（正在播即停，正在停即重播上次電台；無上次回 false）。 */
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

    /** 目前正在播的台是否已收藏（供 radioStatus 回 favorite 旗）。 */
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
            // uuid 每次不同，對不上時靠 name 命中，免刪不到）。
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

    /** self.media.get_volume 本體 (XiaozhiBridge 轉調)。同 systemVolumeGet() 同一條
     *  STREAM_MUSIC，同 +/- pad／播歌／TTS 共用。 */
    public SonarCenter.McpResult mcpGetVolume() {
        AudioManager audioManager =
                (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) {
            return SonarCenter.McpResult.err("AudioManager not available");
        }
        int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        return SonarCenter.McpResult.ok("{\"volume\":" + cur + ",\"max\":" + max + "}");
    }

    /** self.media.set_volume 本體 (XiaozhiBridge 轉調)。與 systemVolumeSet() 同一套
     *  STREAM_MUSIC＋clamp 到 0..max。 */
    public SonarCenter.McpResult mcpSetVolume(org.json.JSONObject arguments) {
        if (!arguments.has("level")) {
            return SonarCenter.McpResult.missingArg("level");
        }
        AudioManager audioManager =
                (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) {
            return SonarCenter.McpResult.err("AudioManager not available");
        }
        int level;
        try {
            Object raw = arguments.get("level");
            if (raw instanceof Number) {
                double d = ((Number) raw).doubleValue();
                if (d != Math.rint(d)) {
                    return SonarCenter.McpResult.err(
                            "level must be an integer, got: " + raw);
                }
                level = ((Number) raw).intValue();
            } else {
                level = Integer.parseInt(String.valueOf(raw).trim());
            }
        } catch (Exception e) {
            return SonarCenter.McpResult.err("level must be an integer, got: "
                    + String.valueOf(arguments.opt("level")));
        }
        if (level < 0) {
            return SonarCenter.McpResult.err("level must be >= 0, got: " + level);
        }
        int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int vol = Math.max(0, Math.min(max, level));
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0);
        return SonarCenter.McpResult.ok("{\"volume\":" + vol + ",\"max\":" + max + "}");
    }
}


