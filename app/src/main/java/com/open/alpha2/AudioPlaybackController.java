package com.open.alpha2;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 將瀏覽器傳來的音訊透過機器人的喇叭播放出去，使用 STREAM_MUSIC 上的標準
 * AudioTrack。這是對講機功能中「瀏覽器麥克風 -> 機器人喇叭」的那一半（另
 * 一半，機器人麥克風 -> 瀏覽器，是 AudioController）。
 *
 * 重要／尚未驗證：機器人的實體喇叭究竟能否透過普通 AudioTrack 到達，還是
 * 被保留給繞過標準 Android 混音器的專用 TTS／音訊管線，尚未經靜態分析確
 * 認——docs/hardware.md 只記載麥克風陣列那一側用於回音消除的專用音訊 DSP
 * 節點（/dev/zl380tw），對喇叭輸出路徑隻字未提。playTestTone() 的存在，
 * 正是為了在於其上建置任何東西之前，能在實體機器上檢查這一點。
 *
 * 與 AudioController／CameraController 相同的「只開啟一次、在整個工作階
 * 段中保持開啟」模式，使用專屬的 HandlerThread，使播放的設定／拆除絕不會
 * 在碰巧呼叫 start()/shutdown() 的任何執行緒（例如 HTTP 工作執行緒）上執
 * 行。
 */
public class AudioPlaybackController {
    private static final String TAG = "AudioPlaybackController";

    // 必須與瀏覽器端編碼器傳送 PCM 時使用的取樣率一致。
    // 16000：alpha2services 自家 TTS (IflytekTTS) 實測用 16000 開 AudioTrack 成功，相容確認。
    // （註：同樣 byte 數下 8kHz 代表雙倍播放時間、對 underrun headroom 大一半；
    // 若再見 underrun/jitter 症狀，這個是其中一個要留意的方向。）
    private static final int SAMPLE_RATE_HZ = 16000;
    private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_OUT_MONO;
    private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    private static final long MAX_SESSION_MS = 5 * 60 * 1000; // 與以下相同的安全理由：
                                                                 // AudioController 的上限

    // 抖動緩衝上限：16kHz 單聲道 16 位元的每秒位元組數 = 32000（由 16000 加
    // 倍回復，因為上方 SAMPLE_RATE_HZ 已改回 16000——此公式必須跟著該變更，否
    // 則上限的實際時長會悄悄減半，而非維持預期的約 600ms）。每個瀏覽器區塊
    // （ScriptProcessorNode bufferSize=4096，以瀏覽器原生取樣率，降頻至
    // 16kHz——見 app-mic.js）實務上約每 50–160ms 到達一次，但區域網路上的
    // HTTP 上傳時序呈突發性（每次 /upload/audio POST 都是獨立的短命 TCP 連線
    // ——「Connection: close」——而非穩定串流），因此區塊可能成群到達而非均勻
    // 間隔。若沒有上限，pcmQueue 在任何此類突發期間都會無限增長，而
    // writeLoop()（只是盡 AudioTrack.write() 允許的速度排空佇列）會持續播放
    // 所有已排隊的內容——意味著一旦積壓形成，播放的音訊會永久地越來越落後於剛
    // 說出的內容（這就是「音訊延遲約 3 秒」的症狀：佇列悄悄累積了約 3 秒的積
    // 壓，並忠實地全部播出，只是越來越晚）。將上限定在約 600ms 音訊，並在超
    // 過上限時丟棄最舊的緩衝區塊，可使延遲保持有界——寧可小幅向前跳過，也不要
    // 無止境增長的延遲，這對即時語音是正確的取捨。
    private static final int JITTER_BUFFER_CAP_BYTES = 32000 * 600 / 1000; // 約 600ms = 19200 位元組

    // writeLoop() 開始寫入 AudioTrack 之前的小型啟動預緩衝——沒有它的話，播放
    // 會在第一個區塊到達時就開始，因此區塊 1 與區塊 2 之間任何突發的空隙都會
    // 立刻使 AudioTrack 內部緩衝區斷糧，並觸發 logcat 中所見的「disabled due
    // to previous underrun, restarting」循環（即「斷斷續續／卡頓」的症狀）。
    // 先等幾個區塊到達，可為 AudioTrack 內部緩衝區提供一些餘裕，以抵禦正常的
    // 上傳抖動。隨下方 bufBytes *4→*8 的變更一併由 2 加寬為 3，理由相同（對
    // 一般網路／排程抖動有更多餘裕）。
    private static final int PREBUFFER_CHUNKS = 3;

    // 閒置中途處理（於 logcat_2026-07-02_09-37-40.txt 之後加入）：該擷取中每
    // 一次「disabled due to previous underrun, restarting」，都發生在
    // /upload/audio POST 之間出現異常大的間隔之後——不只是數十到數百毫秒的一
    // 般網路抖動（JITTER_BUFFER_CAP_BYTES／bufBytes 已能處理），而是真正長達
    // 數秒的停頓（觀察到 569ms、1.4s、1.9s、4.0s、4.3s），其間完全沒有其他
    // HTTP 活動——最可能是瀏覽器分頁的 onaudioprocess 回呼本身被節流／轉入背
    // 景，或說話的人確實在句中停頓了那麼久。任何緩衝大小都無法在不增加數秒延
    // 遲的情況下吸收數秒的真實空隙，而那會違背即時語音的目的。因此，
    // writeLoop() 不再只是等 AudioTrack 原生緩衝區已經耗盡後才對 underrun 作
    // 出反應（聽起來是刺耳的喀答聲／雜音），而是在佇列已空閒 IDLE_PAUSE_MS
    // 後主動呼叫 pause()，待新音訊到達後，再進入與啟動時相同的「等待
    // PREBUFFER_CHUNKS 再 play()」流程——以乾淨的靜音取代有雜音的 underrun 聲，
    // 而這在聽者看來本來就是真實空隙期間實際發生的情況。
    private static final int IDLE_POLL_MS = 10;
    private static final int IDLE_PAUSE_MS = 300;

    private HandlerThread playbackThread;
    private Handler playbackHandler;
    private volatile AudioTrack audioTrack;
    private volatile boolean playing = false;
    private volatile long sessionStart = 0;
    // 從 HTTP 處理執行緒（瀏覽器 POST）排入佇列的 PCM 區塊，由播放執行緒的寫
    // 入迴圈排空。以 JITTER_BUFFER_CAP_BYTES 為界（見上）——一旦佇列所存音訊
    // 超過該量，enqueuePcm() 就會丟棄最舊的區塊，使網路／GC 的一時卡頓只造成
    // 小幅向前跳過，而不是延遲無界增長。
    private final ConcurrentLinkedQueue<byte[]> pcmQueue = new ConcurrentLinkedQueue<>();
    private final java.util.concurrent.atomic.AtomicInteger queuedBytes =
            new java.util.concurrent.atomic.AtomicInteger(0);

    public static final class StartResult {
        public final String error;
        private StartResult(String error) { this.error = error; }
        static StartResult ok() { return new StartResult(null); }
        static StartResult fail(String error) { return new StartResult(error); }
    }

    /** AudioTrack 建失敗共用收尾（start／playTestTone 兩份逐字一樣）：放掉、記 error、開閘。 */
    private static void failTrackInit(AudioTrack track, AtomicReference<String> error, CountDownLatch latch) {
        track.release();
        error.set("AudioTrack failed to initialize (state=" + track.getState() + ")");
        latch.countDown();
    }

    // synchronized：check-then-act 並發時 B 見到 playbackThread 已 assign 但 playbackHandler 仍 null（見 AudioController.start 註解）。
    private synchronized void startThreadIfNeeded() {
        if (playbackThread == null) {
            playbackThread = new HandlerThread("AudioPlaybackControllerThread");
            playbackThread.start();
            playbackHandler = new Handler(playbackThread.getLooper());
        }
    }

    /** 開啟 AudioTrack（若尚未開啟）並啟動其寫入迴圈。可安全重複呼叫——若已在
     * 播放則為空操作。會阻塞呼叫執行緒（不得為主執行緒），直到播放已開始或失
     * 敗。 */
    // synchronized：瀏覽器每 ~240ms 一個 /upload/audio POST，session 開頭幾個並發 start()，第二個唔可以排喺
    // 第一個 writeLoop()（成個播放 session）後面；持鎖到第一個 start 完成（latch 喺 writeLoop 之前 countDown）。
    public synchronized StartResult start(long timeoutMs) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return StartResult.fail("low battery power lock"); // 低電量鎖
        if (audioTrack != null) {
            return StartResult.ok();
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> error = new AtomicReference<>();

        startThreadIfNeeded();
        playbackHandler.post(new Runnable() {
            @Override
            public void run() {
                if (audioTrack != null) {
                    latch.countDown();
                    return;
                }
                int minBufBytes = AudioTrack.getMinBufferSize(
                        SAMPLE_RATE_HZ, CHANNEL_CONFIG, AUDIO_FORMAT);
                if (minBufBytes <= 0) {
                    error.set("AudioTrack.getMinBufferSize() returned " + minBufBytes
                            + " - sample rate/format not supported on this hardware");
                    latch.countDown();
                    return;
                }
                // 由 *4 加寬為 *8，因為 logcat_2026-07-30_08-43-18.txt 顯示「disabled
                // due to previous underrun, restarting」發生在工作階段中途（即播放已順暢
                // 運行一段時間之後，而不只是啟動時——啟動情況已由上方的 PREBUFFER_CHUNKS
                // ／延後 play() 修好）。工作階段中途的 underrun 表示即使抖動緩衝上限的佇
                // 列邏輯運作如設計，AudioTrack 自身的原生緩衝區仍曾短暫耗盡——兩次
                // /upload/audio POST 之間約 240ms 的空隙（一般 HTTP／網路抖動，並無異常）
                // 就足以讓舊的 *4 緩衝區（約 240ms 餘裕）斷糧，幾乎沒有剩餘空間。*8 將該
                // 餘裕加倍，使這類一般的抖動空隙不再完全清空原生緩衝區。
                int bufBytes = minBufBytes * 8;
                Log.i(TAG, "About to construct AudioTrack: STREAM_MUSIC, "
                        + SAMPLE_RATE_HZ + "Hz, CHANNEL_OUT_MONO, ENCODING_PCM_16BIT, "
                        + "minBufBytes=" + minBufBytes + ", bufBytes=" + bufBytes
                        + ", MODE_STREAM");
                try {
                    // 舊式建構子（非 AudioAttributes／AudioFormat.Builder）——較新的 API 在此
                    // 硬體上讓 AudioTrack 初始化直接失敗（state=0／STATE_UNINITIALIZED，即建
                    // 構本身失敗，而不只是播放失敗）。STREAM_MUSIC 是舊 API 中最接近
                    // USAGE_VOICE_COMMUNICATION／CONTENT_TYPE_SPEECH 的對應。
                    AudioTrack track = new AudioTrack(
                            AudioManager.STREAM_MUSIC,
                            SAMPLE_RATE_HZ,
                            CHANNEL_CONFIG,
                            AUDIO_FORMAT,
                            bufBytes,
                            AudioTrack.MODE_STREAM);
                    if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                        failTrackInit(track, error, latch);
                        return;
                    }
                    // 注意：此處刻意不呼叫 play()——見 writeLoop() 的 javadoc。過早呼叫
                    // play() 正是 logcat 中幾乎立即出現「disabled due to previous underrun,
                    // restarting」的真正根因：play() 會立刻把 track 切換為 PLAYING 狀態，並
                    // 馬上開始從其（仍為空的）內部緩衝區消耗資料，因此等到第一個真正的區塊從
                    // 瀏覽器到達時——依 logcat 時序，約在 700ms 到數秒之後——track 早已耗盡，
                    // Android 也已將其停用／重啟。現在 play() 改由 writeLoop() 本身呼叫，且
                    // 只在實際 PCM 資料已寫入之後。
                    audioTrack = track;
                    playing = true;
                    sessionStart = System.currentTimeMillis();
                    Log.i(TAG, "AudioTrack constructed (not yet playing): " + SAMPLE_RATE_HZ
                            + "Hz mono 16-bit, buffer=" + bufBytes + " bytes, STREAM_MUSIC");
                } catch (Exception e) {
                    error.set("AudioTrack open failed: " + e.getMessage());
                    latch.countDown();
                    return;
                }
                latch.countDown();
                writeLoop();
            }
        });

        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                return StartResult.fail("Timed out starting AudioTrack");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return StartResult.fail("Interrupted while starting AudioTrack");
        }
        if (error.get() != null) {
            return StartResult.fail(error.get());
        }
        return StartResult.ok();
    }

    /** 在播放執行緒上執行：等待第一個（些）區塊到達，將其寫入（尚未播放的）
     * AudioTrack，然後才呼叫 play()——之後才進入隨後續區塊到達而排空 pcmQueue
     * 的狀態，直到呼叫 stop() 或達到 MAX_SESSION_MS。
     *
     * 重要：在實際 PCM 資料寫入之前，不得呼叫 play()。在建構時立即呼叫
     * play()（先前的做法）正是 logcat 中幾乎立即出現「disabled due to
     * previous underrun, restarting」的真正根因：play() 會立刻使 AudioTrack
     * 進入 PLAYING 狀態，並馬上開始從其（仍為空的）內部緩衝區消耗資料。
     * Logcat 時序顯示，從 AudioTrack 建構到第一個真正區塊從瀏覽器到達之間的
     * 空隙差異極大——從約 700ms 到 5 秒以上（getUserMedia()／權限提示時機、分
     * 頁焦點、網路建立等都不在本應用程式控制之內）——因此不存在安全的固定逾時
     * 可用來「放棄預緩衝而直接播放」：那麼做只是把 underrun 從「立即」挪到
     * 「逾時觸發而不是真正音訊到達的那一刻」。在呼叫 play() 之前無限期等待真
     * 正的資料，是唯一正確的修法；stop()／MAX_SESSION_MS 仍然限制一個工作階
     * 段整體可等待或運行多久。
     *
     * 工作階段中途的閒置處理（於 logcat_2026-07-02_09-37-40.txt 之後加入）：
     * 該擷取中每一次「disabled due to previous underrun, restarting」，都發
     * 生在 /upload/audio POST 之間出現異常大的間隔之後——不只是數十到數百毫秒
     * 的一般網路抖動（JITTER_BUFFER_CAP_BYTES／已加寬的 bufBytes 已能處理），
     * 而是真正長達數秒的停頓（觀察到 569ms、1.4s、1.9s、4.0s、4.3s），其間完
     * 全沒有其他 HTTP 活動。最可能的原因是瀏覽器分頁的 onaudioprocess 回呼本
     * 身被節流或暫停——例如分頁失去焦點，或說話的人確實在句中停頓了那麼久——這
     * 不是 Android 端程式碼所能阻止的。任何緩衝大小都無法在不增加數秒延遲的
     * 情況下吸收數秒的真實空隙，而那會違背即時語音的目的。因此，與其只等
     * AudioTrack 原生緩衝區已耗盡後才對 underrun 作出反應（聽起來是刺耳的喀
     * 答／雜音），下方的 IDLE_PAUSE_MS 會在佇列空閒達該時間後主動呼叫
     * pause()，並在新音訊到達時，重新進入與啟動時相同的「等待
     * PREBUFFER_CHUNKS 再 play()」流程。這是以乾淨的靜音取代有雜音的
     * underrun 聲，而這在聽者看來本來就是真實空隙期間實際發生的情況——音訊只
     * 是因為沒有人在說話而暫停。 */
    private void writeLoop() {
        if (!prebufferThenPlay()) {
            finishAndReleaseTrack();
            return;
        }

        int idleMs = 0;
        while (playing && audioTrack != null) {
            if (System.currentTimeMillis() - sessionStart > MAX_SESSION_MS) {
                Log.i(TAG, "Playback session hit MAX_SESSION_MS - stopping");
                playing = false;
                break;
            }
            byte[] pcm = pcmQueue.poll();
            if (pcm == null) {
                idleMs += IDLE_POLL_MS;
                if (idleMs >= IDLE_PAUSE_MS) {
                    Log.i(TAG, "No audio for " + idleMs + "ms - pausing AudioTrack "
                            + "proactively (avoids an audible underrun click/glitch) "
                            + "and waiting for a fresh prebuffer before resuming");
                    try {
                        audioTrack.pause();
                    } catch (Exception ignored) {
                        // Track 可能已處於不良狀態；下方 prebufferThenPlay() 自己的 play() 呼叫
                        // 會暴露任何真正的問題。
                    }
                    if (!prebufferThenPlay()) {
                        finishAndReleaseTrack();
                        return;
                    }
                    idleMs = 0;
                    continue;
                }
                try {
                    Thread.sleep(IDLE_POLL_MS); // 短暫的閒置等待，而非忙碌空轉
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                continue;
            }
            idleMs = 0;
            queuedBytes.addAndGet(-pcm.length);
            // AudioTrack.write() 會阻塞直到其內部緩衝區有空間——這是所期望的背壓（不
            // 要比硬體實際能播放的速度更快地解碼／排隊），不是缺陷，只要 playing 仍
            // 能被及時設為 false 即可（write() 在緩衝區接受資料後即返回，因此迴圈至
            // 少每個區塊會重新檢查一次 playing）。
            audioTrack.write(pcm, 0, pcm.length);
        }

        finishAndReleaseTrack();
    }

    /** 等待並將 PREBUFFER_CHUNKS 份量的真實資料寫入 audioTrack，但「不」立即
     * 播放（MODE_STREAM 允許在 play() 之前 write()——資料只是排在 AudioTrack
     * 內部緩衝區中），待緩衝到該量後再呼叫 play()。啟動工作階段時，以及
     * writeLoop() 的工作階段中途閒置偵測暫停 AudioTrack、需要在恢復前重新填
     * 充時，都會使用——兩種情況為何都需要同樣的「在真實資料入列前不播放」處理，
     * 見 writeLoop() 的 javadoc。
     *
     * @return 若播放應繼續（成功（重新）啟動，或因呼叫端只需直接返回的正常原
     * 因而停止）則為 true；就呼叫端的行動而言，false 實際上與 true 並無區別
     * ——當 playing／audioTrack 變為 false／null 時，兩條路徑都會歸流到
     * writeLoop() 中的 finishAndReleaseTrack()，因此此布林值主要是讓
     * writeLoop() 的呼叫處讀起來清楚地表示「這一步是否完成」。 */
    private boolean prebufferThenPlay() {
        int chunksWritten = 0;
        while (playing && audioTrack != null && chunksWritten < PREBUFFER_CHUNKS) {
            if (System.currentTimeMillis() - sessionStart > MAX_SESSION_MS) {
                Log.i(TAG, "Playback session hit MAX_SESSION_MS while (re)prebuffering - stopping");
                playing = false;
                return false;
            }
            byte[] pcm = pcmQueue.poll();
            if (pcm == null) {
                try {
                    Thread.sleep(IDLE_POLL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                continue;
            }
            queuedBytes.addAndGet(-pcm.length);
            audioTrack.write(pcm, 0, pcm.length);
            chunksWritten++;
        }
        if (playing && audioTrack != null && chunksWritten > 0) {
            audioTrack.play();
            Log.i(TAG, "AudioTrack play() called after prebuffering " + chunksWritten + " chunk(s)");
        }
        return playing && audioTrack != null;
    }

    /** 每條 writeLoop() 離開路徑共用的收尾——停止／釋放 audioTrack 並清空佇列。
     * 獨立抽出，是因為工作階段中途的閒置暫停路徑（現在可從主迴圈內部直接離開
     * writeLoop()，而不只是在底部）不需要在每個 return 處重複這段程式。 */
    private void finishAndReleaseTrack() {
        AudioTrack track = audioTrack;
        audioTrack = null;
        pcmQueue.clear();
        queuedBytes.set(0);
        if (track != null) {
            try {
                track.stop();
            } catch (Exception ignored) {
            }
            try {
                track.release();
            } catch (Exception ignored) {
            }
        }
    }

    /** 將原始 PCM（16kHz 單聲道 16 位元，與上方 SAMPLE_RATE_HZ／
     * CHANNEL_CONFIG／AUDIO_FORMAT 一致）排入佇列以供播放。若播放未在運行則
     * 為空操作——呼叫端應已先呼叫 start() 並檢查其結果。
     *
     * 以 JITTER_BUFFER_CAP_BYTES 為界：若佇列已存的音訊超過該量（上傳突發到
     * 達的速度快於 writeLoop() 排空的速度——見上方欄位的 javadoc），就會先丟
     * 棄最舊的已排隊區塊，讓新區塊仍能加入，而積壓不再增長。這是以小幅向前跳
     * 過換取播放延遲保持有界，而不是每個區塊都盡責地播放卻越來越晚、永無止境。 */
    public void enqueuePcm(byte[] pcm) {
        if (!playing) {
            return;
        }
        pcmQueue.add(pcm);
        int total = queuedBytes.addAndGet(pcm.length);
        while (total > JITTER_BUFFER_CAP_BYTES) {
            byte[] dropped = pcmQueue.poll();
            if (dropped == null) {
                break; // writeLoop() 同時在排空——佇列已在趕上
            }
            total = queuedBytes.addAndGet(-dropped.length);
        }
    }

    /** 停止播放並釋放 AudioTrack。不同於 AudioController 的 stopIfIdle()（只
     * 有在所有訂閱者都離開後才關閉，因為可能有多個瀏覽器分頁同時在看相機／麥
     * 克風），播放本質上是單一工作階段／按住說話，因此任何明確的停止都直接停
     * 掉它。 */
    public void stop() {
        playing = false; // writeLoop() 會自行察覺並在其執行緒上釋放
    }

    public void shutdown() {
        // 與 AudioController.shutdown() 一樣的 race：playing=false 之後, writeLoop()
        // 要多跑一個 loop iteration 才會發現、接著才做 finishAndReleaseTrack()
        // (audioTrack.stop()/release()) —— 這個 release 本身是在 playbackHandler
        // 那條 playback thread 裡做的, quitSafely() 不會中斷它, 但如果 shutdown()
        // 之後很快又有人 start(), 新一輪會開一條新 HandlerThread, 有機會和舊那條
        // 還在做 release() 的 thread 短暫並行, 兩邊都拿著 AudioTrack/audioTrack
        // 這個共享狀態。跟 AudioController.shutdown() 的做法看齊: 用一個 post 到
        // playbackHandler 的 Runnable + CountDownLatch, 等實際 release 完成才返回。
        if (playbackHandler == null) {
            playing = false;
            if (playbackThread != null) {
                playbackThread.quitSafely();
            }
            return;
        }
        playing = false;
        HandlerDrain.awaitQueueDrain(playbackHandler, HandlerDrain.DEFAULT_TIMEOUT_MS);
        if (playbackThread != null) {
            playbackThread.quitSafely();
        }
    }

    /**
     * 在一次呼叫中掃描多種 AudioTrack 設定（取樣率 x 模式），記錄並回傳每個
     * 組合實際的 getState() 結果。之所以存在，是因為 start()／playTestTone()
     * 各自只嘗試一種固定設定，而迄今嘗試的每一種設定（16kHz/MODE_STREAM、
     * 16kHz/MODE_STATIC、44100Hz/MODE_STREAM）都以 state=0 失敗，但
     * alpha2services 自己的 TTS 引擎卻能在同一程序空間內成功開啟 16kHz 的
     * AudioTrack——這個掃描是為了找出在此硬體上「任何」第三方應用程式可建構的
     * AudioTrack 設定是否能運作，而不是每次 logcat 往返只猜一個假設。
     */
    public String diagnoseAudioTrack(long timeoutMs) {
        final StringBuilder results = new StringBuilder();
        final CountDownLatch latch = new CountDownLatch(1);
        startThreadIfNeeded();
        playbackHandler.post(new Runnable() {
            @Override
            public void run() {
                int[] ratesToTry = {8000, 11025, 16000, 22050, 44100};
                for (int rate : ratesToTry) {
                    for (int mode : new int[]{AudioTrack.MODE_STATIC, AudioTrack.MODE_STREAM}) {
                        String modeLabel = (mode == AudioTrack.MODE_STATIC) ? "STATIC" : "STREAM";
                        String label = rate + "Hz/" + modeLabel;
                        try {
                            int minBuf = AudioTrack.getMinBufferSize(
                                    rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                            if (minBuf <= 0) {
                                String line = label + ": getMinBufferSize=" + minBuf + " (unsupported)";
                                Log.i(TAG, "diagnoseAudioTrack: " + line);
                                results.append(line).append("\n");
                                continue;
                            }
                            int bufSize = (mode == AudioTrack.MODE_STATIC) ? minBuf : minBuf * 2;
                            AudioTrack track = new AudioTrack(
                                    AudioManager.STREAM_MUSIC,
                                    rate,
                                    AudioFormat.CHANNEL_OUT_MONO,
                                    AudioFormat.ENCODING_PCM_16BIT,
                                    bufSize,
                                    mode);
                            String line = label + ": minBuf=" + minBuf + ", state="
                                    + track.getState()
                                    + (track.getState() == AudioTrack.STATE_INITIALIZED
                                            ? " (OK)" : " (FAILED)");
                            Log.i(TAG, "diagnoseAudioTrack: " + line);
                            results.append(line).append("\n");
                            track.release();
                        } catch (Exception e) {
                            String line = label + ": threw " + e.getClass().getSimpleName()
                                    + ": " + e.getMessage();
                            Log.i(TAG, "diagnoseAudioTrack: " + line);
                            results.append(line).append("\n");
                        }
                    }
                }
                latch.countDown();
            }
        });
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return results.toString();
    }

    /**
     * 直接播放一段短測試音——它「不是」對講機資料路徑的一部分，純粹是為了回答
     * 本類別 javadoc 中那個懸而未決的問題：普通 AudioTrack 究竟能不能傳到機
     * 器人的實體喇叭？產生 1 秒的 440Hz 正弦波，並以 AudioTrack.MODE_STREAM
     * 播放。原本使用 MODE_STATIC（原則上對單一短片段較簡單），但
     * diagnoseAudioTrack() 的掃描發現，在此硬體上 MODE_STATIC 於每個取樣率都
     * 直接失敗（state=2/STATE_NO_STATIC_DATA），而 MODE_STREAM 在每個取樣率
     * 都成功——這才是造成「測試音失敗」的真正原因，而對講機路徑（在 start()
     * 中早已使用 MODE_STREAM）運作正常。對一次性的片段而言，MODE_STREAM 只是
     * 意味著一次寫入整個緩衝區並呼叫 play()——它會自行排空，不需要持續餵資料。
     */
    public StartResult playTestTone(long timeoutMs) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return StartResult.fail("low battery power lock"); // 低電量鎖
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> error = new AtomicReference<>();
        startThreadIfNeeded();
        playbackHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    int durationMs = 1000;
                    int sampleCount = SAMPLE_RATE_HZ * durationMs / 1000;
                    short[] samples = new short[sampleCount];
                    double freqHz = 440.0;
                    for (int i = 0; i < sampleCount; i++) {
                        double t = i / (double) SAMPLE_RATE_HZ;
                        samples[i] = (short) (Short.MAX_VALUE * 0.5
                                * Math.sin(2 * Math.PI * freqHz * t));
                    }
                    byte[] pcm = new byte[sampleCount * 2];
                    for (int i = 0; i < sampleCount; i++) {
                        pcm[i * 2] = (byte) (samples[i] & 0xFF);
                        pcm[i * 2 + 1] = (byte) ((samples[i] >> 8) & 0xFF);
                    }

                    int minBufBytes = AudioTrack.getMinBufferSize(
                            SAMPLE_RATE_HZ, CHANNEL_CONFIG, AUDIO_FORMAT);
                    // MODE_STREAM 的緩衝區只需至少達到驅動程式的最小值——不同於 MODE_STATIC，
                    // 它不需要與音訊片段長度完全相符，因為 write() 是將資料餵入其中，而不是
                    // 由緩衝區一次容納整個片段。
                    int bufBytes = Math.max(minBufBytes, pcm.length);
                    Log.i(TAG, "About to construct AudioTrack (test tone): STREAM_MUSIC, "
                            + SAMPLE_RATE_HZ + "Hz, CHANNEL_OUT_MONO, ENCODING_PCM_16BIT, "
                            + "bufferSize=" + bufBytes + " bytes, MODE_STREAM");
                    AudioTrack track = new AudioTrack(
                            AudioManager.STREAM_MUSIC,
                            SAMPLE_RATE_HZ,
                            CHANNEL_CONFIG,
                            AUDIO_FORMAT,
                            bufBytes,
                            AudioTrack.MODE_STREAM);
                    if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                        failTrackInit(track, error, latch);
                        return;
                    }
                    track.write(pcm, 0, pcm.length);
                    track.play();
                    Log.i(TAG, "Test tone playing: 440Hz, " + durationMs + "ms");
                    // 在片段播完後稍待片刻再釋放，而非立即釋放——音訊仍在排空時釋放可能會把它
                    // 截斷。
                    new Handler(playbackThread.getLooper()).postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                track.stop();
                            } catch (Exception ignored) {
                            }
                            try {
                                track.release();
                            } catch (Exception ignored) {
                            }
                        }
                    }, durationMs + 300);
                } catch (Exception e) {
                    error.set("Test tone playback failed: " + e.getMessage());
                }
                latch.countDown();
            }
        });
        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                return StartResult.fail("Timed out playing test tone");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return StartResult.fail("Interrupted while playing test tone");
        }
        if (error.get() != null) {
            return StartResult.fail(error.get());
        }
        return StartResult.ok();
    }
}

