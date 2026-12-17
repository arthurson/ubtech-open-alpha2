package com.open.alpha2;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import com.theeasiestway.opus.Constants;
import com.theeasiestway.opus.Opus;

import java.io.IOException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 第二階段：小智（XiaoZhi）音訊路徑的麥克風擷取與編碼，以及解碼與播放兩半，
 * 使用 theeasiestway/android-opus-codec（app/libs/ 中的 opus.aar）作為
 * Opus JNI 層。刻意獨立於 AudioController／
 * AudioPlaybackController (the walkie-talkie feature's mic/speaker classes) rather than
 * reusing them - three concrete reasons:
 *
 *  1. 不同的取樣率：小智 WebSocket 協定的 hello 握手承諾
 *     to 16kHz mono, 60ms frames (see XiaozhiClient.buildHelloMessage()); the
 *     對講機組合則以 8kHz 運行，以降低 decodeAudioData() 的負擔
 *     browser (see AudioController.java's SAMPLE_RATE_HZ comment) - these can't share
 *     one AudioRecord/AudioTrack instance without one side silently mis-resampling.
 *  2. Different wire format: walkie-talkie sends/receives raw/WAV-wrapped PCM over
 *     HTTP；這裡經由已開啟的 XiaozhiClient 傳送／接收 Opus 編碼幀
 *     WebSocket.
 *  3. 獨立的生命週期：小智語音工作階段與對講機工作階段
 *     在概念上是兩個不相關的功能，只是剛好都要用麥克風——如何避免衝突，見下方 start() 上
 *     類似 micGuard() 的互斥說明，
 *     而不是悄悄允許兩個 AudioRecord 開啟互相爭奪硬體。
 *
 * 執行期閘控：每個會碰到此類別的進入點都必須先檢查
 * XiaozhiClient.isAudioSupported() (API 21+) - see MainActivity#handleXiaozhiApi's
 * 「mic/start」端點。此類別本身不會在內部再檢查該閘，
 * 讓檢查只存在於唯一一處。
 *
 * 與 AudioController／AudioPlaybackController 相同的「每工作階段只開啟一次、專用 HandlerThread」模式，
 * 理由也相同（AudioRecord／AudioTrack／Opus JNI 呼叫
 * 絕不應在碰巧呼叫 start()/stop() 的任何執行緒上執行，且 start()／
 * stop() 必須同步阻塞，使呼叫端得到明確的就緒／失敗結果）。
 */
public class XiaozhiAudioController {
    private static final String TAG = "XiaozhiAudioController";

    // 必須與 XiaozhiClient 的 hello 訊息中送出的 audio_params 完全一致——伺服
    // 器會依本裝置所宣告的內容協商自己的編碼器／解碼器，因此若這兩處漸行漸遠，
    // 會悄悄使兩個方向的音訊都損壞。
    private static final int SAMPLE_RATE_HZ = 16000;
    private static final int CHANNEL_IN_CONFIG = AudioFormat.CHANNEL_IN_MONO;
    private static final int CHANNEL_OUT_CONFIG = AudioFormat.CHANNEL_OUT_MONO;
    private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    private static final int FRAME_DURATION_MS = 60;
    // 16000 取樣／秒 × 0.060 秒 = 960 取樣／幀——這是 16kHz 下受支援的 Opus
    // 幀大小（Opus 幀大小為 2.5/5/10/20/40/60ms；60ms 是最大的標準大小，對於
    // 可接受數十毫秒延遲的語音助理用途，可使每幀的協定／JNI 開銷維持在低水準）。
    // 保留為普通 int，用於 PCM 緩衝區大小計算（下方 pcmBuf／pmcQueue 的運算），
    // 即使 Opus.encode()／decode() 本身接收的是 Constants.FrameSize 物件，而
    // 非直接接收這個 int——見下方 FRAME_SIZE。（更正自此檔案較早的版本：
    // encode()／decode() 的 (short[], int) 多載在編譯後的 opus.aar 中其實是
    // 「private」——見 FRAME_SIZE 的 javadoc。）
    private static final int SAMPLES_PER_FRAME = SAMPLE_RATE_HZ * FRAME_DURATION_MS / 1000;
    // 唯一接收幀大小參數的公開 encode()／decode() 多載需要
    // Constants.FrameSize 物件（經由其 Companion，因為從 Java 的角度看，
    // Kotlin 的 companion 成員不是 static）——已對照編譯後 opus.aar 的方法存
    // 取旗標確認（javap／常數池檢查顯示 (short[], int) 多載被標為 private，
    // 很可能是函式庫自己公開的 (short[], FrameSize) 多載所委派的內部輔助方法）。
    // _960() 與 SAMPLES_PER_FRAME 的值（960）完全吻合。
    private static final Constants.FrameSize FRAME_SIZE = Constants.FrameSize.Companion._960();

    private static final long MAX_SESSION_MS = 5 * 60 * 1000; // 相同的安全上限
                                                                 // 理由與
                                                                 // AudioController／
                                                                 // AudioPlaybackController 相同

    // 傳入（伺服器 -> 裝置）解碼後 PCM 的抖動緩衝，理由與
    // AudioPlaybackController.JITTER_BUFFER_CAP_BYTES 相同：限制網路卡頓期間
    // 可累積多少積壓，使播放延遲保持很小，而不是無界增長。16000 位元組／秒
    // （16kHz 單聲道 16 位元）× 0.6 秒 = 9600 位元組。
    private static final int JITTER_BUFFER_CAP_BYTES = SAMPLE_RATE_HZ * 2 * 600 / 1000;
    private static final int PREBUFFER_FRAMES = 3; // 與下列相同的啟動 underrun 理由：
                                                      // AudioPlaybackController.PREBUFFER_CHUNKS
    private static final int IDLE_POLL_MS = 10;
    private static final int IDLE_PAUSE_MS = 300;

    /** 由 XiaozhiClient 實作——使此控制器完全不必知道 WebSocket 連線本身的任何
     * 事。在此控制器自己的擷取執行緒上呼叫；不得阻塞。 */
    public interface EncodedFrameSink {
        void onEncodedFrame(byte[] opusData) throws IOException;
    }

    private HandlerThread captureThread;
    private Handler captureHandler;
    private volatile AudioRecord audioRecord;
    private volatile boolean capturing = false;
    private volatile long captureSessionStart = 0;
    private volatile Opus encoder;
    private volatile EncodedFrameSink frameSink;

    private HandlerThread playbackThread;
    private Handler playbackHandler;
    private volatile AudioTrack audioTrack;
    private volatile boolean playing = false;
    private volatile long playbackSessionStart = 0;
    private volatile Opus decoder;
    private final ConcurrentLinkedQueue<byte[]> pcmQueue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queuedBytes = new AtomicInteger(0);

    public static final class StartResult {
        public final String error;
        private StartResult(String error) { this.error = error; }
        static StartResult ok() { return new StartResult(null); }
        static StartResult fail(String error) { return new StartResult(error); }
    }

    // ================= 擷取（麥克風 -> Opus -> 接收端）=================

    // 兩個並發 startCapture()／startPlayback() 會令 startXxxThreadIfNeeded() 嘅 check-then-act 互踩：B 見到 thread 已 assign
    // 但 handler 要等 getLooper() 返回先 assign → handler.post() NPE；就算冇 NPE，第二個 Runnable 排喺第一個
    // 嘅迴圈（成個 session）後面 → timeout。同 AudioController.start() 一樣做法：持鎖到第一個 start 完成。
    // capture 同 playback 各一把鎖（互不相干，唔好互相等）。
    private final Object captureLock = new Object();
    private final Object playbackLock = new Object();

    private void startCaptureThreadIfNeeded() {
        if (captureThread == null) {
            captureThread = new HandlerThread("XiaozhiAudioCaptureThread");
            captureThread.start();
            captureHandler = new Handler(captureThread.getLooper());
        }
    }

    /** 開啟麥克風，啟動專用的 Opus 編碼器實例，並開始將 60ms 的 Opus 幀串流到
     * {@code sink}，直到呼叫 stop()。可安全重複呼叫——若已在擷取則為空操作。
     * 會阻塞呼叫執行緒（不得為主執行緒），直到擷取已開始或失敗——對應
     * AudioController 的 start(long) 契約。 */
    public StartResult startCapture(EncodedFrameSink sink, long timeoutMs) {
        synchronized (captureLock) {
            return startCaptureLocked(sink, timeoutMs);
        }
    }

    private StartResult startCaptureLocked(EncodedFrameSink sink, long timeoutMs) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return StartResult.fail("low battery power lock"); // 低電量鎖
        if (audioRecord != null) {
            return StartResult.ok();
        }
        frameSink = sink;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> error = new AtomicReference<>();

        startCaptureThreadIfNeeded();
        captureHandler.post(new Runnable() {
            @Override
            public void run() {
                if (audioRecord != null) {
                    latch.countDown();
                    return;
                }
                int minBufBytes = AudioRecord.getMinBufferSize(
                        SAMPLE_RATE_HZ, CHANNEL_IN_CONFIG, AUDIO_FORMAT);
                if (minBufBytes <= 0) {
                    error.set("AudioRecord.getMinBufferSize() returned " + minBufBytes
                            + " - 16kHz mono not supported on this hardware");
                    latch.countDown();
                    return;
                }
                int bufBytes = Math.max(minBufBytes * 4, SAMPLES_PER_FRAME * 2 * 4);
                Opus opus;
                try {
                    opus = new Opus();
                    int initResult = opus.encoderInit(Constants.SampleRate.Companion._16000(),
                            Constants.Channels.Companion.mono(), Constants.Application.Companion.voip());
                    if (initResult < 0) {
                        error.set("Opus encoderInit failed, code=" + initResult);
                        latch.countDown();
                        return;
                    }
                } catch (Throwable t) {
                    // 刻意使用 Throwable（而非 Exception）：缺少或不相容的原生 .so 會表現為
                    // UnsatisfiedLinkError，那是 Error 而不是 Exception——這正是
                    // XiaozhiClient.isAudioSupported() 的 API 等級閘門所要避免的失敗模式，但
                    // 萬一該閘門被繞過，或對某台裝置判斷有誤，這個 catch 就是最後一道防線。
                    error.set("Opus encoder init threw: " + t.getMessage());
                    latch.countDown();
                    return;
                }
                try {
                    AudioRecord rec = new AudioRecord(MediaRecorder.AudioSource.MIC,
                            SAMPLE_RATE_HZ, CHANNEL_IN_CONFIG, AUDIO_FORMAT, bufBytes);
                    if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                        rec.release();
                        opus.encoderRelease();
                        error.set("AudioRecord failed to initialize (state="
                                + rec.getState() + ")");
                        latch.countDown();
                        return;
                    }
                    rec.startRecording();
                    if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                        rec.release();
                        opus.encoderRelease();
                        error.set("AudioRecord.startRecording() did not enter RECORDING state");
                        latch.countDown();
                        return;
                    }
                    audioRecord = rec;
                    encoder = opus;
                    capturing = true;
                    captureSessionStart = System.currentTimeMillis();
                    Log.i(TAG, "XiaoZhi mic capture started: " + SAMPLE_RATE_HZ
                            + "Hz mono 16-bit, " + FRAME_DURATION_MS + "ms frames, Opus VOIP mode");
                } catch (Exception e) {
                    opus.encoderRelease();
                    error.set("AudioRecord open failed: " + e.getMessage());
                    latch.countDown();
                    return;
                }
                latch.countDown();
                captureLoop();
            }
        });

        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                return StartResult.fail("Timed out starting XiaoZhi mic capture");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return StartResult.fail("Interrupted while starting XiaoZhi mic capture");
        }
        if (error.get() != null) {
            return StartResult.fail(error.get());
        }
        return StartResult.ok();
    }

    /** 在擷取執行緒上執行：每次精確讀取一幀份量的 PCM（阻塞——
     * AudioRecord.read() 會等到足夠的取樣），編碼後，將 Opus payload 交給接
     * 收端。每次讀取對應一次編碼呼叫，符合協定固定的 60ms frame_duration——不
     * 同於 AudioController 的 WAV 區塊串流（可容忍任何區塊大小），Opus 幀邊
     * 界由 SAMPLES_PER_FRAME 固定，不得拆分／合併。 */
    private void captureLoop() {
        short[] pcmBuf = new short[SAMPLES_PER_FRAME];
        // 2026-08 診斷: 用來查「說話完全沒反應」是否因為 mic 實際錄到的是靜音/垃圾
        // 數據 (例如 adev_open_input_stream HAL 層 fallback 開到的 stream 沒真正
        // 接到硬體), 還是聲音本身沒問題、只是協議/server 側的事。每大概 2 秒
        // (約 33 個 60ms frame) print 一次這個 frame 的 RMS 和 peak amplitude,
        // 不會 flood log 但足夠在下次錄音時直接從 log 看到有沒有真正錄到聲 - 如果一直
        // 都是 0 或者接近 0, 就證明是 HAL/mic 層問題; 如果說話的時候數值有明顯升,
        // 就證明錄音正常, 問題在 server/協議層。
        int frameCounter = 0;
        final int LOG_EVERY_N_FRAMES = 33;

        while (capturing && audioRecord != null) {
            if (System.currentTimeMillis() - captureSessionStart > MAX_SESSION_MS) {
                Log.i(TAG, "XiaoZhi capture session hit MAX_SESSION_MS - stopping");
                capturing = false;
                break;
            }
            int totalRead = 0;
            while (totalRead < pcmBuf.length && capturing) {
                int n = audioRecord.read(pcmBuf, totalRead, pcmBuf.length - totalRead);
                if (n < 0) {
                    Log.w(TAG, "AudioRecord.read() returned error code " + n);
                    capturing = false;
                    break;
                }
                totalRead += n;
            }
            if (!capturing || totalRead < pcmBuf.length) {
                break; // 關閉時的不完整幀——不值得編碼／傳送
            }
            frameCounter++;
            if (frameCounter % LOG_EVERY_N_FRAMES == 0) {
                long sumSq = 0;
                short peak = 0;
                for (short s : pcmBuf) {
                    sumSq += (long) s * (long) s;
                    short abs = (short) Math.abs((int) s);
                    if (abs > peak) peak = abs;
                }
                double rms = Math.sqrt(sumSq / (double) pcmBuf.length);
                Log.i(TAG, "XiaoZhi capture level check: rms=" + String.format(java.util.Locale.US, "%.1f", rms)
                        + " peak=" + peak + " (silence ~= rms<50)");
            }
            try {
                short[] encoded = encoder.encode(pcmBuf, FRAME_SIZE);
                if (encoded != null && encoded.length > 0) {
                    byte[] opusBytes = shortsToBytes(encoded);
                    EncodedFrameSink sink = frameSink;
                    if (sink != null) {
                        sink.onEncodedFrame(opusBytes);
                    }
                }
            } catch (IOException e) {
                // 接收端（XiaozhiClient）無法傳送——最可能是 WebSocket 在工作階段中途斷線。
                // 停止擷取，而不是繼續編碼沒有人能收到的音訊；MainActivity 的「mic/stop」
                // 端點，或重新連線後的新「mic/start」會讓它恢復。
                Log.w(TAG, "Encoded frame sink failed, stopping capture: " + e.getMessage());
                capturing = false;
                break;
            } catch (Exception e) {
                Log.w(TAG, "Opus encode failed for one frame, skipping: " + e.getMessage());
                // 略過這一幀，而不是中止整個工作階段——單次編碼失敗（例如暫時性的 JNI 小
                // 狀況）不應殺掉原本健康的擷取工作階段。
            }
        }

        AudioRecord rec = audioRecord;
        audioRecord = null;
        if (rec != null) {
            try { rec.stop(); } catch (Exception ignored) { }
            try { rec.release(); } catch (Exception ignored) { }
        }
        Opus enc = encoder;
        encoder = null;
        if (enc != null) {
            try { enc.encoderRelease(); } catch (Exception ignored) { }
        }
    }

    /** 停止擷取並釋放麥克風與編碼器。會阻塞直到完全釋放，理由同
     * AudioController.shutdown() 的同步拆除（之後立刻做其他麥克風相關動作的
     * 呼叫端——例如將麥克風交還給 alpha2services 的喚醒詞引擎——不得與仍在進行
     * 的釋放發生競態）。 */
    public void stopCapture() {
        capturing = false;
        frameSink = null;
        if (captureHandler == null) return;
        HandlerDrain.awaitQueueDrain(captureHandler, HandlerDrain.DEFAULT_TIMEOUT_MS);
    }

    public boolean isCapturing() {
        return capturing;
    }

    // ================= 播放（Opus <- 伺服器 -> AudioTrack）=================

    private void startPlaybackThreadIfNeeded() {
        if (playbackThread == null) {
            playbackThread = new HandlerThread("XiaozhiAudioPlaybackThread");
            playbackThread.start();
            playbackHandler = new Handler(playbackThread.getLooper());
        }
    }

    /** 開啟 AudioTrack 與專用的 Opus 解碼器實例，並啟動寫入迴圈。可安全重複呼
     * 叫——若已在播放則為空操作。會阻塞呼叫執行緒（不得為主執行緒），直到播放
     * 已開始或失敗。 */
    public StartResult startPlayback(long timeoutMs) {
        synchronized (playbackLock) {
            return startPlaybackLocked(timeoutMs);
        }
    }

    private StartResult startPlaybackLocked(long timeoutMs) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return StartResult.fail("low battery power lock"); // 低電量鎖
        if (audioTrack != null) {
            return StartResult.ok();
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> error = new AtomicReference<>();

        startPlaybackThreadIfNeeded();
        playbackHandler.post(new Runnable() {
            @Override
            public void run() {
                if (audioTrack != null) {
                    latch.countDown();
                    return;
                }
                int minBufBytes = AudioTrack.getMinBufferSize(
                        SAMPLE_RATE_HZ, CHANNEL_OUT_CONFIG, AUDIO_FORMAT);
                if (minBufBytes <= 0) {
                    error.set("AudioTrack.getMinBufferSize() returned " + minBufBytes
                            + " - 16kHz mono not supported on this hardware");
                    latch.countDown();
                    return;
                }
                int bufBytes = minBufBytes * 8; // 與下列相同的餘裕理由：
                                                  // AudioPlaybackController's bufBytes
                Opus opus;
                try {
                    opus = new Opus();
                    int initResult = opus.decoderInit(Constants.SampleRate.Companion._16000(),
                            Constants.Channels.Companion.mono());
                    if (initResult < 0) {
                        error.set("Opus decoderInit failed, code=" + initResult);
                        latch.countDown();
                        return;
                    }
                } catch (Throwable t) {
                    error.set("Opus decoder init threw: " + t.getMessage());
                    latch.countDown();
                    return;
                }
                try {
                    // 舊式建構子，對應 AudioPlaybackController 自己記載的發現：較新的
                    // AudioAttributes／AudioFormat.Builder 建構子在此硬體上初始化失敗。
                    AudioTrack track = new AudioTrack(
                            AudioManager.STREAM_MUSIC,
                            SAMPLE_RATE_HZ,
                            CHANNEL_OUT_CONFIG,
                            AUDIO_FORMAT,
                            bufBytes,
                            AudioTrack.MODE_STREAM);
                    if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                        track.release();
                        opus.decoderRelease();
                        error.set("AudioTrack failed to initialize (state="
                                + track.getState() + ")");
                        latch.countDown();
                        return;
                    }
                    // 刻意尚未呼叫 play()——見 writeLoop()／prebufferThenPlay()，避免
                    // underrun 的理由與 AudioPlaybackController 相同。
                    audioTrack = track;
                    decoder = opus;
                    playing = true;
                    playbackSessionStart = System.currentTimeMillis();
                    pcmQueue.clear();
                    queuedBytes.set(0);
                    Log.i(TAG, "XiaoZhi playback constructed (not yet playing): "
                            + SAMPLE_RATE_HZ + "Hz mono 16-bit, buffer=" + bufBytes + " bytes");
                } catch (Exception e) {
                    opus.decoderRelease();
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
                return StartResult.fail("Timed out starting XiaoZhi playback");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return StartResult.fail("Interrupted while starting XiaoZhi playback");
        }
        if (error.get() != null) {
            return StartResult.fail(error.get());
        }
        return StartResult.ok();
    }

    /** 每當伺服器送來二進位（Opus）幀時，由 XiaozhiClient 的讀取迴圈（另一個
     * 執行緒）呼叫。立即解碼（相對於網路 I/O，JNI 解碼的成本很低），並將產生
     * 的 PCM 排入佇列供 writeLoop() 排空——對應 AudioPlaybackController 的
     * enqueuePcm() 模式：在生產者執行緒上解碼／準備音訊，但只從專屬執行緒寫
     * 入 AudioTrack。若播放尚未啟動（startPlayback() 還沒被呼叫，或已停止），
     * 就悄悄丟棄該幀，而不是緩衝沒人會播放的音訊。
     *
     *  2026-08 修正 (真機證實的 bug, 表現為大量 "E/CodecOpus [decode] error:
     *  corrupted stream", 307 次一個 session): 之前這裡用 bytesToShorts(opusData)
     *  將收到的壓縮 Opus bytes 轉成 short[] 再傳到 decode(short[], FrameSize) 這個
     *  overload。問題在 bytesToShorts() 用 "bytes.length / 2" 來決定輸出
     *  short[] 的長度 - 這假設了 opusData 長度一定是雙數, 但 Opus 是
     *  variable-length codec, 每個 encoded frame 的實際 byte 數會隨音頻內容/
     *  bitrate 浮動, 完全可能是單數。單數長度的時候, 整數除法會悄悄地截斷最後
     *  一個 byte, 讓 decoder 收到一個少了一個 byte、不完整的 compressed
     *  bitstream, 觸發 corrupted stream (Opus 用 range coder, 對 bitstream
     *  完整性很敏感, 少一個 byte 就足以讓整個 frame decode 失敗) - 這也解釋了
     *  為什麼不是每個 frame 都撞到 (取決於那個 frame 剛好是不是單數長度, 機率上
     *  接近一半)。Opus class (見 com.theeasiestway.opus.Opus) 本身其實已經有
     *  真正接受/回傳 byte[] 的 decode(byte[], FrameSize) overload, 完全不用這層
     *  byte[]<->short[] 轉換, 也沒有任何長度奇偶問題 - 這裡改用這個, 連
     *  bytesToShorts() 這個 helper 都不再需要 (shortsToBytes() 仍然用於 encode
     *  那邊, 沒有這個 bug: 轉換方向是 short[]->byte[], 長度由 short[].length*2
     *  決定, 保證是雙數, 沒截斷風險)。 */
    public void onIncomingOpusFrame(byte[] opusData) {
        Opus dec = decoder;
        if (dec == null || !playing) return;
        byte[] pcmBytes;
        try {
            pcmBytes = dec.decode(opusData, FRAME_SIZE);
        } catch (Exception e) {
            Log.w(TAG, "Opus decode failed for one frame, dropping: " + e.getMessage());
            return;
        }
        if (pcmBytes == null || pcmBytes.length == 0) return;
        pcmQueue.add(pcmBytes);
        int total = queuedBytes.addAndGet(pcmBytes.length);
        while (total > JITTER_BUFFER_CAP_BYTES) {
            byte[] dropped = pcmQueue.poll();
            if (dropped == null) break;
            total = queuedBytes.addAndGet(-dropped.length);
        }
    }

    /** 與 AudioPlaybackController.writeLoop() 相同的「預緩衝再 play()／主動閒
     * 置暫停」結構——完整的避免 underrun 理由見該類別的 javadoc，在此完全適用。 */
    private void writeLoop() {
        if (!prebufferThenPlay()) {
            finishAndReleasePlayback();
            return;
        }

        int idleMs = 0;
        while (playing && audioTrack != null) {
            if (System.currentTimeMillis() - playbackSessionStart > MAX_SESSION_MS) {
                Log.i(TAG, "XiaoZhi playback session hit MAX_SESSION_MS - stopping");
                playing = false;
                break;
            }
            byte[] pcm = pcmQueue.poll();
            if (pcm == null) {
                idleMs += IDLE_POLL_MS;
                if (idleMs >= IDLE_PAUSE_MS) {
                    try {
                        audioTrack.pause();
                    } catch (Exception ignored) {
                    }
                    if (!prebufferThenPlay()) {
                        finishAndReleasePlayback();
                        return;
                    }
                    idleMs = 0;
                }
                try {
                    Thread.sleep(IDLE_POLL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                continue;
            }
            idleMs = 0;
            queuedBytes.addAndGet(-pcm.length);
            try {
                audioTrack.write(pcm, 0, pcm.length);
            } catch (Exception e) {
                Log.w(TAG, "AudioTrack.write() failed, stopping playback: " + e.getMessage());
                playing = false;
                break;
            }
        }
        finishAndReleasePlayback();
    }

    /** 等待 PREBUFFER_FRAMES 累積（以短輪詢迴圈為界，而非無限期——不同於
     * AudioPlaybackController 的串流，小智語音回覆可能根本不會到來，只要伺服
     * 器沒有話要說，例如輪次之間的靜默），寫入它們，然後呼叫 play()。若在等
     * 待期間播放已被停止則回傳 false。 */
    private boolean prebufferThenPlay() {
        int waited = 0;
        final int MAX_PREBUFFER_WAIT_MS = 3000;
        while (playing && audioTrack != null && pcmQueue.size() < PREBUFFER_FRAMES) {
            if (waited >= MAX_PREBUFFER_WAIT_MS) {
                break; // 放棄預緩衝，播放佇列中現有的內容（可能為零）
            }
            try {
                Thread.sleep(IDLE_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            waited += IDLE_POLL_MS;
        }
        if (!playing || audioTrack == null) return false;
        byte[] pcm;
        while ((pcm = pcmQueue.poll()) != null) {
            queuedBytes.addAndGet(-pcm.length);
            try {
                audioTrack.write(pcm, 0, pcm.length);
            } catch (Exception e) {
                Log.w(TAG, "AudioTrack.write() failed during prebuffer: " + e.getMessage());
                return false;
            }
        }
        try {
            audioTrack.play();
        } catch (Exception e) {
            Log.w(TAG, "AudioTrack.play() failed: " + e.getMessage());
            return false;
        }
        return true;
    }

    private void finishAndReleasePlayback() {
        AudioTrack track = audioTrack;
        audioTrack = null;
        if (track != null) {
            try { track.stop(); } catch (Exception ignored) { }
            try { track.release(); } catch (Exception ignored) { }
        }
        Opus dec = decoder;
        decoder = null;
        if (dec != null) {
            try { dec.decoderRelease(); } catch (Exception ignored) { }
        }
        pcmQueue.clear();
        queuedBytes.set(0);
    }

    /** 停止播放並釋放 AudioTrack 與解碼器。會阻塞直到完全釋放，理由同
     * stopCapture()。 */
    public void stopPlayback() {
        playing = false;
        if (playbackHandler == null) return;
        HandlerDrain.awaitQueueDrain(playbackHandler, HandlerDrain.DEFAULT_TIMEOUT_MS);
    }

    public boolean isPlaying() {
        return playing;
    }

    // ================= 關閉（兩個半邊）=================

    /** 擷取與播放的完整拆除——由 MainActivity#onDestroy() 呼叫。不同於
     * stopCapture()／stopPlayback()，這也會結束 HandlerThread，對應
     * AudioController.shutdown() 的兩階段模式（阻塞等待進行中的釋放，然後
     * quitSafely()）。 */
    public void shutdown() {
        stopCapture();
        stopPlayback();
        if (captureThread != null) {
            captureThread.quitSafely();
        }
        if (playbackThread != null) {
            playbackThread.quitSafely();
        }
    }

    // ================= PCM/Opus <-> byte[] 轉換 =================

    /** encode() 的 short[] overload 用來編碼 PCM 樣本 (short[] 天生就是 16-bit
     *  audio sample 的原生表達方式, 和 AudioRecord/AudioTrack 一致, 不用額外
     *  byte-order 轉換), 但 encode() 的輸出 (壓縮 Opus payload) 沒有任何 16-bit
     *  sample 語意, 只是借用這個 library 通用的 "array of 16-bit units"
     *  return type - 所以要用這個 helper 轉成扁平 byte[] 才能塞進 WebSocket
     *  binary frame。Little-endian, 和 AudioController.wrapPcmAsWav 用的
     *  ByteOrder.LITTLE_ENDIAN 一致。
     *
     *  這裡的轉換方向 (short[] -> byte[]) 長度一定是 shorts.length*2, 保證是
     *  雙數, 沒截斷風險 - 對稱的反方向 (byte[] -> short[], 曾經叫
     *  bytesToShorts()) 就不是這樣, 因為 Opus 是 variable-length codec, 收到的
     *  壓縮 byte[] 長度可能是單數, "/2" 整數除法會悄悄地截斷最後一個 byte, 導致
     *  真機證實的 "corrupted stream" decode error (307 次一個 session) - 2026-08
     *  已經將 onIncomingOpusFrame() 改用 Opus class 本身提供、真正接受/回傳
     *  byte[] 的 decode(byte[], FrameSize) overload, 完全繞過這個轉換, 所以
     *  bytesToShorts() 這個 helper 已經刪掉, 不留下一個「看起來對但實際有 bug」
     *  的方法引誘之後的人再用它。 */
    private static byte[] shortsToBytes(short[] shorts) {
        byte[] bytes = new byte[shorts.length * 2];
        for (int i = 0; i < shorts.length; i++) {
            bytes[i * 2] = (byte) (shorts[i] & 0xFF);
            bytes[i * 2 + 1] = (byte) ((shorts[i] >> 8) & 0xFF);
        }
        return bytes;
    }
}

