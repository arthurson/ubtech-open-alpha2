package com.open.alpha2;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 將機器人的麥克風音訊串流給任意數量已訂閱的 HTTP 用戶端，採用與
 * CameraController 相同的「只開啟一次再扇出」模式（而不是每位聽者各做一
 * 次擷取／釋放週期）。
 *
 * AudioRecord 只開啟「一次」並持續錄音；每約 CHUNK_MS 的 PCM 會被包上各
 * 自獨立的 WAV 標頭，並交給每位訂閱者。每個區塊各帶一個獨立標頭（而不是
 * 整個串流共用一個標頭），每個區塊會多花 44 位元組的開銷，但表示每個區塊
 * 都能獨立解碼——瀏覽器端只需對每個區塊呼叫
 * AudioContext.decodeAudioData()，不必追蹤持續中的串流位置，也不必處理在
 * 先前 fetch 中到達的標頭。
 *
 * 所有 AudioRecord 呼叫都在擁有自己 Looper 的專屬背景執行緒上進行，理由
 * 與 CameraController 相同：回呼／阻塞式讀取不應在碰巧呼叫
 * start()/stop() 的任何呼叫端執行緒上執行。
 */
public class AudioController {
    private static final String TAG = "AudioController";
    // 16000：瀏覽器送 PCM 那個 sample rate 對齊用。注意：16000 的 bytes/sec 是
    // 8000 的兩倍，若日後實測見聽聲越聽越慢／斷續，可懷疑 chunk decode 負擔，
    // 考慮縮短 CHUNK_MS 或者退回 8000。
    private static final int SAMPLE_RATE_HZ = 16000;
    private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO;
    private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    private static final int CHUNK_MS = 500; // 延遲與開銷的取捨：區塊越小，
                                               // 聽起來越「即時」，但在瀏覽器端要更頻繁地付出 decodeAudioData 的每次呼
                                               // 叫開銷——在 100ms（每秒 10 次解碼）下，光是該開銷就足以跟不上到達速率，
                                               // 造成播放延遲逐漸累積與可聞的卡頓
                                               // 應要求移除：此處原本會把任一麥克風工作階段強制限制在 5 分鐘，不論是否
                                               // 仍有用戶端在收聽，作為 stopIfIdle() 偵測用戶端斷線之外的第二道安全網
                                               // （見 readLoop() 舊的檢查）。stopIfIdle()——在 HTTP 用戶端斷線後
                                               // handleMicStream() 的 out.write() 觸發 broken pipe 時啟動——仍是將麥克風
                                               // 釋放回 alpha2services 喚醒詞引擎的主要機制，不受此次移除影響。代價是：
                                               // 若某個用戶端連線以從不產生寫入失敗的方式消失（之後不再嘗試任何區塊、
                                               // socket 也從未明確關閉），麥克風現在可能無限期維持佔用，而不是在 5 分鐘
                                               // 後被強制釋放。目前 logcat 中尚未觀察到這類情況。

    /** 一個以 WAV 包裝的 PCM 區塊，加上單調遞增的序號，對應
     * CameraController.Frame。 */
    public static final class Chunk {
        public final byte[] wav;
        public final long seq;

        Chunk(byte[] wav, long seq) {
            this.wav = wav;
            this.seq = seq;
        }
    }

    /** 訂閱以接收產生的每個音訊區塊（在音訊執行緒上呼叫——不得阻塞，也不得回呼
     * AudioController）。 */
    public interface ChunkListener {
        void onChunk(Chunk chunk);
    }

    private HandlerThread audioThread;
    private Handler audioHandler;
    private volatile AudioRecord audioRecord;
    private volatile boolean recording = false;
    private volatile long chunkSeq = 0;
    private final Set<ChunkListener> listeners = new CopyOnWriteArraySet<>();

    /** 開啟麥克風的結果：null 表示成功。 */
    public static final class StartResult {
        public final String error;
        private StartResult(String error) { this.error = error; }
        static StartResult ok() { return new StartResult(null); }
        static StartResult fail(String error) { return new StartResult(error); }
    }

    private void startAudioThreadIfNeeded() {
        if (audioThread == null) {
            audioThread = new HandlerThread("AudioControllerThread");
            audioThread.start();
            audioHandler = new Handler(audioThread.getLooper());
        }
    }

    /**
     * 開啟麥克風（若尚未開啟）並開始持續錄音。可安全重複呼叫——若已在錄音則為
     * 空操作。會阻塞呼叫執行緒（不得為主執行緒），直到錄音已開始或失敗。
     */
    // synchronized：兩個並發 start()（例如兩個分頁／auto-reconnect 撞期）會令 startAudioThreadIfNeeded() 嘅
    // check-then-act 互相踩——B 見到 audioThread 已非 null 就跳過建立，但 audioHandler 要等 getLooper() 返回先 assign，
    // B 於是 audioHandler.post() NPE；就算冇 NPE，兩個 Runnable 都排上同一條 HandlerThread 時，第二個要排喺
    // 第一個嘅 readLoop()（成個錄音 session）後面，5 秒 timeout 失敗。持鎖到第一個 start 完成（latch 於 readLoop 之前
    // countDown），第二個就會走 fast-path 直接成功。start() 內唔會 call 返回持有同一把鎖嘅路徑，唔會死鎖。
    public synchronized StartResult start(long timeoutMs) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return StartResult.fail("low battery power lock"); // 低電量鎖
        // recording 已經 false、但 audioRecord 還未 null 的窗口（release 要等
        // readLoop() blocking read 完成）：若只見 audioRecord != null 就當成功，
        // 但實際上沒有開新一輪 readLoop()；舊 readLoop() 很快發現 recording==false 自行結束、
        // release 掉 audioRecord。結果新的 HTTP client 雖然 subscribe() 了
        // listener, 但永遠沒有 onChunk() 被 call, handleMicStream() 那個
        // queue.take() 就會永久阻塞 - 前端表現為按了聽但完全靜音、都不會有任何
        // error/reconnect (因為 HTTP response 一早已經 200 OK 了)。
        //
        // 加上 recording 這個 flag 一起 check: 只有兩者都還成立才當「已經開著,
        // 不用再開一次」, 否則就算 audioRecord 還未 null 都應該走下去 - 下面
        // audioHandler.post() 那個 Runnable 會排在 stopIfIdle()/shutdown() 早前
        // post 過來那個 release Runnable 之後才執行 (同一條 HandlerThread, FIFO
        // queue), 所以到真正執行的時候舊的 audioRecord 實際上一定已經 release 完,
        // 不會撞到「同一時間兩個 AudioRecord 並存」。
        if (audioRecord != null && recording) {
            return StartResult.ok();
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> error = new AtomicReference<>();

        startAudioThreadIfNeeded();
        audioHandler.post(new Runnable() {
            @Override
            public void run() {
                // 這裡要再驗一次 recording (不只是 audioRecord != null) - 原因和
                // start() 頭段的 comment 一樣: 這個 Runnable 排在 audioHandler 的
                // queue 尾, 前面可能還有 stopIfIdle()/shutdown() 早前 post 過來那個
                // 「等 readLoop 結束」的 Runnable 還沒執行完 (readLoop() 本身也是在
                // 這條 thread 上跑著 blocking read(), 要等它完成才會執行到後面排著
                // 隊的 Runnable)。走到這一刻如果 audioRecord 還未 null 但
                // recording 已經是 false, 就代表舊的 recording session 快要結束
                // 但還沒真正 release - 這時候不應該假裝「已經開著」就走人, 否則
                // 很快 audioRecord 就會被舊 readLoop() release 成 null, 而這一次
                // start() 的 caller 完全不知道, 沒有再開新一輪 readLoop() 之下,
                // subscribe() 了的 listener 就永遠收不到任何 chunk。應該走下去重新
                // 開一個新的 AudioRecord + readLoop()。
                if (audioRecord != null && recording) {
                    latch.countDown();
                    return;
                }
                int minBufBytes = AudioRecord.getMinBufferSize(
                        SAMPLE_RATE_HZ, CHANNEL_CONFIG, AUDIO_FORMAT);
                if (minBufBytes <= 0) {
                    error.set("AudioRecord.getMinBufferSize() returned " + minBufBytes
                            + " - sample rate/format not supported on this hardware");
                    latch.countDown();
                    return;
                }
                // 最小值的數倍，讓錄音執行緒有餘裕，避免驅動程式自身的環形緩衝區開始覆寫
                // 尚未讀取的音訊。
                int bufBytes = minBufBytes * 4;
                try {
                    AudioRecord rec = new AudioRecord(MediaRecorder.AudioSource.MIC,
                            SAMPLE_RATE_HZ, CHANNEL_CONFIG, AUDIO_FORMAT, bufBytes);
                    if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                        rec.release();
                        error.set("AudioRecord failed to initialize (state="
                                + rec.getState() + ")");
                        latch.countDown();
                        return;
                    }
                    rec.startRecording();
                    if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                        rec.release();
                        error.set("AudioRecord.startRecording() did not enter RECORDING state");
                        latch.countDown();
                        return;
                    }
                    audioRecord = rec;
                    recording = true;
                    Log.i(TAG, "AudioRecord started: " + SAMPLE_RATE_HZ + "Hz mono 16-bit, "
                            + "buffer=" + bufBytes + " bytes");
                } catch (Exception e) {
                    error.set("AudioRecord open failed: " + e.getMessage());
                    latch.countDown();
                    return;
                }
                latch.countDown();
                readLoop();
            }
        });

        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                return StartResult.fail("Timed out starting AudioRecord");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return StartResult.fail("Interrupted while starting AudioRecord");
        }
        if (error.get() != null) {
            return StartResult.fail(error.get());
        }
        return StartResult.ok();
    }

    /** 在音訊執行緒上執行：持續讀取 PCM，並將 WAV 包裝的區塊交給每位訂閱者，
     * 直到停止錄音。 */
    private void readLoop() {
        int bytesPerChunk = (SAMPLE_RATE_HZ * CHUNK_MS / 1000) * 2; // 16 位元 = 每個取樣 2 位元組
        byte[] pcmBuf = new byte[bytesPerChunk];

        while (recording && audioRecord != null) {
            int totalRead = 0;
            while (totalRead < pcmBuf.length && recording) {
                int n = audioRecord.read(pcmBuf, totalRead, pcmBuf.length - totalRead);
                if (n < 0) {
                    Log.w(TAG, "AudioRecord.read() returned error code " + n);
                    recording = false;
                    break;
                }
                totalRead += n;
            }
            if (!recording || totalRead <= 0) {
                break;
            }
            byte[] wav = wrapPcmAsWav(pcmBuf, totalRead);
            Chunk chunk = new Chunk(wav, ++chunkSeq);
            for (ChunkListener l : listeners) {
                l.onChunk(chunk);
            }
        }

        // 迴圈已結束（錄音設為 false、閒置逾時或讀取錯誤）——在此釋放，而不必要求
        // 每個呼叫路徑都記得去做。
        AudioRecord rec = audioRecord;
        audioRecord = null;
        if (rec != null) {
            try {
                rec.stop();
            } catch (Exception ignored) {
            }
            try {
                rec.release();
            } catch (Exception ignored) {
            }
        }
    }

    /** 以標準 44 位元組的 WAV 標頭包裝原始 PCM，使每個區塊都能由瀏覽器的
     * AudioContext.decodeAudioData() 獨立解碼。 */
    private static byte[] wrapPcmAsWav(byte[] pcm, int pcmLength) {
        int byteRate = SAMPLE_RATE_HZ * 2; // 單聲道，16 位元
        ByteArrayOutputStream out = new ByteArrayOutputStream(44 + pcmLength);
        ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put(new byte[]{'R', 'I', 'F', 'F'});
        header.putInt(36 + pcmLength);
        header.put(new byte[]{'W', 'A', 'V', 'E'});
        header.put(new byte[]{'f', 'm', 't', ' '});
        header.putInt(16); // fmt 區塊大小
        header.putShort((short) 1); // PCM
        header.putShort((short) 1); // 單聲道
        header.putInt(SAMPLE_RATE_HZ);
        header.putInt(byteRate);
        header.putShort((short) 2); // 區塊對齊（聲道數 × 每取樣位元組數）
        header.putShort((short) 16); // 每取樣位元數
        header.put(new byte[]{'d', 'a', 't', 'a'});
        header.putInt(pcmLength);
        out.write(header.array(), 0, 44);
        out.write(pcm, 0, pcmLength);
        return out.toByteArray();
    }

    public void subscribe(ChunkListener listener) {
        listeners.add(listener);
    }

    public void unsubscribe(ChunkListener listener) {
        listeners.remove(listener);
    }

    /**
     * 停止錄音並釋放麥克風。只有在沒有剩餘的
     * 串流訂閱者時才釋放——請從用戶端斷線路徑呼叫，而非依固定
     * 排程，這樣關閉一個瀏覽器分頁時不會把串流從其他分頁底下截斷
     * another that's still listening.
     *
     *  stopIfIdle() 不等 readLoop() 真正 release 會重蹈 shutdown() 舊 bug：
     *  readLoop() 在 audioHandler background thread 跑 blocking read()（等下一個
     *  audio buffer 才返回，看 CHUNK_MS）。recording=false 之後，readLoop() 要
     * 等那次 read() 完成才會發現、接著才 audioRecord.release()/audioRecord=null。
     *
     * 這段「等 read() 完成」的時間窗口, 加上前端 app-mic.js 的 auto-reconnect
     * (10 秒靜音逾時 -> HTTP stream 斷開 -> 1 秒後重連) 讓問題實際可見: 如果新一輪
     * handleMicStream() (新 HTTP thread) 剛好撞到這個窗口 call audioController.start(),
     * start() 見到 audioRecord 還不是 null 就立刻 "return StartResult.ok()" 假裝
     * 開了新一輪 recording, 但實際上沒有 subscribe 到新一輪 read loop - 舊那個
     * readLoop() 很快就會 release 掉 audioRecord, 讓新 HTTP stream 之後完全
     * 收不到任何 chunk, 觸發下一次 10 秒逾時, 讓 mic 好像「反反覆覆被 alpha2
     * 自己拿回」。跟 shutdown() 的做法看齊: 用一個 post 到 audioHandler 的
     * Runnable + CountDownLatch, 等實際 release 完成才返回。
     */
    public void stopIfIdle() {
        if (!listeners.isEmpty()) {
            return;
        }
        recording = false; // readLoop() 會自行察覺並在其執行緒上釋放
        if (audioHandler == null) {
            return;
        }
        HandlerDrain.awaitQueueDrain(audioHandler, HandlerDrain.DEFAULT_TIMEOUT_MS);
    }

    /** 若目前沒有串流用戶端訂閱則為 true——也就是 stopIfIdle() 確實會釋放麥克
     * 風，而不是讓它繼續為另一位聽者運作。 */
    public boolean hasNoListeners() {
        return listeners.isEmpty();
    }

    public void shutdown() {
        // 不等 readLoop() 收尾就 quitSafely() 會撞舊 race：recording=false 之後, readLoop() 要多跑一個 loop iteration 才會發現、
        // 接著才做 audioRecord.release() —— 這個 release 本身是在 audioHandler
        // 那條 audio thread 上做的 posted Runnable 裡跑著, quitSafely() 不會
        // 中斷它, 但如果 shutdown() 之後很快又有人 start(), 新一輪
        // startAudioThreadIfNeeded() 會開一條新 HandlerThread, 有機會和舊那條
        // 還在做 release() 的 audio thread 短暫並行, 兩邊都拿著
        // AudioRecord/audioRecord 這個共享狀態。跟 CameraController.shutdown()/
        // forceStopAndWait() 的做法看齊: 用一個 post 到 audioHandler 的
        // Runnable + CountDownLatch, 等實際 release 完成才返回, 讓 caller 不用自己
        // 記得留時間差。
        if (audioHandler == null) {
            recording = false;
            if (audioThread != null) {
                audioThread.quitSafely();
            }
            return;
        }
        recording = false;
        HandlerDrain.awaitQueueDrain(audioHandler, HandlerDrain.DEFAULT_TIMEOUT_MS);
        if (audioThread != null) {
            audioThread.quitSafely();
        }
    }
}

