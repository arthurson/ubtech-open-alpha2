package com.open.alpha2;

import android.content.Context;
import android.media.AudioManager;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import com.ubtechinc.alpha.hardware.HeadKeyPoller;


/**
 * 頭頂 +/- pad 手勢包：pad 事件接線、press/hold 音量連發、雙鍵總停。
 *
 * sendevent 直打 /dev/input/event0 已驗明：0x5a/0x5b 音量落/停、
 * 0x5e 總停（停歌）/0x5f 無東西，見下面 onGestureCode。
 * 擁有關係：
 * - MainActivity 只留：接線（onCreate 建構＋start、onDestroy shutdown()）
 *   與 Host 實現（0x5e 總停鍵轉交 SpeechCenter，TTS orchestration 已搬）。
 * - Pad 燈本身早已在 LedCenter；提示音在 RingtoneCenter；動作/音樂/電台
 *   經傳入的同一個 ActionDirect/AudioCenter。
 */
public final class GestureCenter {
    private static final String TAG = "GestureCenter";

    /**
     * 宿主縫：0x5e 雙鍵總停鍵要一併停止 TTS（正本在 SpeechCenter，MainActivity 轉交）。
     */
    public interface Host {
        void stopAllSpeech();
    }

    private final Context appContext;
    private final Handler mainHandler;
    private final LedCenter ledCenter;
    private final RingtoneCenter ringtoneCenter;
    private final ActionDirect actionDirect;
    private final AudioCenter audioCenter;
    private final Host host;

    public GestureCenter(Context context, Handler mainHandler, LedCenter ledCenter,
            RingtoneCenter ringtoneCenter, ActionDirect actionDirect, AudioCenter audioCenter,
            Host host) {
        this.appContext = context.getApplicationContext();
        this.mainHandler = mainHandler;
        this.ledCenter = ledCenter;
        this.ringtoneCenter = ringtoneCenter;
        this.actionDirect = actionDirect;
        this.audioCenter = audioCenter;
        this.host = host;
        audioManager = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
    }

    /** onDestroy 共用：停連發＋放 tick＋下來個 poller。 */
    public void shutdown() {
        stopVolumeRepeat();
        if (tickPool != null) {
            try { tickPool.release(); } catch (Throwable ignore) {}
            tickPool = null;
            tickSoundId = 0;
        }
        headKeyPoller.setListener(null);
        try { headKeyPoller.stop(); } catch (Throwable ignored) {}
    }

    private final HeadKeyPoller headKeyPoller = new HeadKeyPoller();
    private Runnable volumeRepeater;
    private AudioManager audioManager;
    private static final long VOLUME_REPEAT_INTERVAL_MS = 300;
    // 連發世代＋上限：release（0x5b/0x5d）是停連發的唯一開關——跌了（native
    // state stuck 沒有報放手／舊 instance 殘留鏈／stop 與 run 中撞期），條鏈
    // 就會無限跑，要 reboot 先停。世代：每次 start/stop 即+1，舊 runnable
    // 對不上即收工；上限：300ms 一格，20格＝6秒封頂（正常 hold 鬆手早過
    // 6秒，無感；按足6秒不放，停一停再按過就得）。兩樣都是main thread
    // 專用（start/stop/run 全經 mainHandler 排）。
    private int volumeRepeatGen = 0;
    /** 上次總停（0x5e）時間，頭板 0x81 幀同 HeadKeyPoller 按鍵共用 1 秒去重。 */
    private volatile long lastStopAllMs = -1;
    private static final int VOLUME_REPEAT_MAX_TICKS = 20;
    // 每格音量 tick 聲：系統 Effect_Tick.ogg（硬件音量按鈕同一個聲），經 SoundPool
    //播（低延遲，不必為了 80ms 的 blip 開整個 MediaPlayer）。跟 STREAM_MUSIC
    // 即時音量比例播——較小聲的時候 tick 小聲，靜音的時候不響，與系統行為一致。
    // FLAG_PLAY_SOUND 只是 tick 未 load 好之前的後備（第一下可能趕不切）。
    private android.media.SoundPool tickPool;
    private int tickSoundId = 0;
    private static final String TICK_PATH = "/system/media/audio/ui/Effect_Tick.ogg";
    // native 長命時 hold/release 語意是真（press→hold→release），
    // 下面 press 即行一格＋repeat、release 即停，剛剛好。跌落 Java poll 後備
    // 才是 click 模型（按即整個 down+up、放手沒有聲），當時 tap 照行一格，
    // hold/repeat 沒有得弄（driver 沒有報）。
    // 不用雙擊窗：交替試按鈕會誤觸播 squat。雙鍵總停行面板按鈕／小智按鈕；synthetic 0x5e 到不到都不估。
    // HeadKeyPoller 直讀 /dev/input/event0。
    public void start() {
        // HeadKeyPoller 經 Listener 直連，不經 EventBus "gesture" 事件。
        // head_key/head_key_native 照舊轉送 EventBus，供 WebSocket log 備查。
        headKeyPoller.setListener(new HeadKeyPoller.Listener() {
            @Override public void onGesture(int eventCode) {
                // 0x5a-0x5d（音量＋燈）經回調線程直行——全部落手都是
                // volatile 寫／post 去單線程／binder call，線程安全，不必經
                // main 排隊等塞車；0x5e 總停重（動作＋TTS＋播歌），留在 main。
                // 0x5f 只關燈，直行。
                if (eventCode == 0x5e) mainHandler.post(() -> onGestureCode(eventCode));
                else onGestureCode(eventCode);
            }
            @Override public void onHeadKeyNative(int code) {
                EventBus.get().publish("head_key_native", "{\"code\":" + code + "}");
            }
        });
        try { headKeyPoller.start(); } catch (Throwable t) { Log.w(TAG, "headKeyPoller start failed", t); }
        ensureTickLoaded();
    }
    /**
     * 回應透過 {@code come.ubt.alpha2.gesture} 廣播的頭部觸控板「手勢」。
     *
     * 這些在 SDK 中「沒有」文件說明（docs/sensors-and-events.md 只列出原始的
     * `come.ubt.alpha2.gesture` action／extra 名稱，並未說明它帶有什麼值）——以下
     * 的值是從真實機器人的 WebSocket 事件日誌中擷取的：
     *
     *   "-" pad pressed  -> 23041 (0x5a01)      "-" pad released -> 23297 (0x5b01)
     *   "+" pad pressed  -> 23553 (0x5c01)      "+" pad released -> 23809 (0x5d01)
     *   both pressed     -> 24065 (0x5e01, high byte 94 decimal)   both released -> 24321 (0x5f01)
     *
     * 每個值的低位元組都是 0x01；高位元組（0x5a-0x5f，90-95）是 6 種按下／放開
     * 組合各自獨立、依序排列的事件碼——也就是說，這個
     * extra 在此帶的是複合值（eventCode << 8 | 0x01），而非欄位名稱
     * 所暗示的單純「方向」。對應為：「-」／「+」按住即重複
     * volume down/up every VOLUME_REPEAT_INTERVAL_MS until release; pressing both (high
     * 位元組 94，十進位）會觸發完整的全部停止（動作／語音／本地音樂／
     * radio - see stopAllViaPads()/onGestureCode()'s 0x5e case), matching the
     * 小智面板的「⏹ 全部停止」按鈕；同時放開兩者則不做額外動作。
     */
    private void onGestureCode(int code) {
        switch (code) {
            case 0x5a: // "-" pressed：即行一格先，repeat 跟著排；
                // native 長命當時 release 先停（正常 hold）；poll 後備 click
                // 當時 release 8ms 後就到，repeat 即停，僅行到這一格。
                ledCenter.setPadMinusHeld(true);
                ledCenter.padLedUpdate();
                stepVolume(false);
                startVolumeRepeat(false);
                break;
            case 0x5b: // 「-」已放開
                ledCenter.setPadMinusHeld(false);
                stopVolumeRepeat();
                ledCenter.padLedUpdate();
                break;
            case 0x5c: // "+" pressed：同上
                ledCenter.setPadPlusHeld(true);
                ledCenter.padLedUpdate();
                stepVolume(true);
                startVolumeRepeat(true);
                break;
            case 0x5d: // 「+」已放開
                ledCenter.setPadPlusHeld(false);
                stopVolumeRepeat();
                ledCenter.padLedUpdate();
                break;
            case 0x5e: // both pressed (raw gesture code 94, decimal) - 全部停止:
                       // 跟小智面板那顆「⏹ 全部停止」
                       // 按鈕 (xiaozhiStopAll(), 見 app-xiaozhi.js) 看齊, 一次
                       // 停止動作/小智說話/本地音樂/電台這四樣東西。
                       // （click 模型下這個 case 只靠 synthetic 0x5e＋raw 雙按
                       // 狀態，實測未見過，自己不會亂開火；雙擊窗已刪，見上。）
                // 原廠頭鍵 6（interrupt）會先 checkPowerSave() 離開省電。
                lastStopAllMs = SystemClock.elapsedRealtime();
                PowerControl.exitPowerSaveIfNeeded(appContext);
                stopAllViaPads();
                break;
            case 0x5f: // 兩者皆已放開：無需再做任何事
                ledCenter.setPadMinusHeld(false);
                ledCenter.setPadPlusHeld(false);
                ledCenter.padLedUpdate();
                break;
            default:
                // 未知的手勢碼——不屬於上述 6 個已確認的值；忽略。
                break;
        }
    }
    /**
     * 頭板 0x81 幀（原廠 head switch 嘅 HEADER_SEND_KEY）：4＝音量＋、5＝音量－、
     * 6／7＝總停（原廠先 checkPowerSave 離開省電）。同 {@link HeadKeyPoller} 按鍵並存，
     * 總停以 1 秒去重避免同一下按鍵行兩次。
     */
    public void onHeadMcuKey(int key) {
        if (key == 4) {
            stepVolume(true);
        } else if (key == 5) {
            stepVolume(false);
        } else if (key == 6 || key == 7) {
            long now = SystemClock.elapsedRealtime();
            if (lastStopAllMs >= 0 && now - lastStopAllMs < 1000L) return;
            mainHandler.post(() -> onGestureCode(0x5e));
        }
    }
    /** 雙鍵總停（僅 synthetic 0x5e＋raw 雙按狀態先到；重複 0x5e 由 HeadKeyPoller 擋）。 */
    private void stopAllViaPads() {
        ledCenter.setPadMinusHeld(true);
        ledCenter.setPadPlusHeld(true);
        ledCenter.padLedUpdate();
        stopVolumeRepeat(); // 以防其中一個觸控板已被按住
        ringtoneCenter.playStopCue(); // 獨特的「停止」提示音——必須跟隨 STREAM_MUSIC 音量
        // pure-direct：一鍵全停（動作截停+蹲下站起回位，含拍頭雙 pad 觸發），
        // 與 HTTP action/stop 與語義。
        actionDirect.stopActionWithRecovery();
        host.stopAllSpeech();
        audioCenter.stopLocalMusicPlayback();
        audioCenter.stopRadioPlayback();
        // 沒有 0x5f 到就要靠這個 failsafe 關燈；但期間有新按下按鈕（世代動了）就
        // 收手——人們按正在住那個不關得（epoch 見 LedCenter）。
        final int epoch = ledCenter.getPadHeldEpoch();
        mainHandler.postDelayed(new Runnable() {
            @Override public void run() {
                if (ledCenter.getPadHeldEpoch() != epoch) return;
                ledCenter.setPadMinusHeld(false);
                ledCenter.setPadPlusHeld(false);
                ledCenter.padLedUpdate();
            }
        }, 1500);
    }

    /** 即行一格音量（tap 靠這一下，不靠 repeat）。行完即更頭燈綠色音量計＋tick 一聲。 */
    private void stepVolume(boolean up) {
        if (audioManager != null) {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    up ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI | (tickReady() ? 0 : AudioManager.FLAG_PLAY_SOUND));
            playTick();
            ledCenter.showVolumeMeter();
        }
    }

    /** SoundPool 預載（start() 做一次；load 是非同步，頭幾下趕不切就靜）。 */
    private void ensureTickLoaded() {
        if (tickPool != null) return;
        try {
            if (android.os.Build.VERSION.SDK_INT >= 21) {
                tickPool = new android.media.SoundPool.Builder()
                        .setMaxStreams(1)
                        .setAudioAttributes(new android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build())
                        .build();
            } else {
                tickPool = new android.media.SoundPool(1, AudioManager.STREAM_MUSIC, 0);
            }
            tickSoundId = tickPool.load(TICK_PATH, 1);
        } catch (Throwable t) {
            Log.w(TAG, "tick load failed", t);
            tickPool = null;
            tickSoundId = 0;
        }
    }

    private boolean tickReady() {
        return tickPool != null && tickSoundId != 0;
    }

    /** 跟即時音量比例 tick 一聲；未 load 好／靜音就不出聲（不抛）。 */
    private void playTick() {
        try {
            if (!tickReady() || audioManager == null) return;
            int level = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (level <= 0 || max <= 0) return;
            float v = Math.max(0f, Math.min(1f, (float) level / max));
            tickPool.play(tickSoundId, v, v, 1, 0, 1.0f);
        } catch (Throwable ignore) {
        }
    }
    /**
     * 啟動（或重新啟動）每隔 VOLUME_REPEAT_INTERVAL_MS 重複一次的音量步進，
     * 在 AudioManager 的單步 API 之上模擬按住不放的行為。
     *
     * click 模型：第一格由 stepVolume() 即行（見 0x5a/0x5c），
     * 這裡僅排之後的 repeat（release 8ms 後就到，多數立即停；留下是為了
     * 萬一有 firmware 真是報 hold）。
     *
     * FLAG_PLAY_SOUND 只是 tick 未 load 好之前的後備（見 stepVolume）；頂格／底格
     * 的時候 Android 自己靜默（行不動就不響），不必另外處理。
     */
    private void startVolumeRepeat(boolean up) {
        stopVolumeRepeat(); // 先停舊鏈（世代+1 殺舊 runnable＋清場）
        final int gen = volumeRepeatGen; // 領養新世代（不再+1，不是每次 start 跳兩級）
        final int[] ticks = new int[1];
        volumeRepeater = new Runnable() {
            @Override
            public void run() {
                if (gen != volumeRepeatGen) return; // 舊世代（已停／被新鏈取代）
                if (++ticks[0] > VOLUME_REPEAT_MAX_TICKS) { stopVolumeRepeat(); return; }
                if (audioManager != null) {
                    audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                            up ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER,
                            AudioManager.FLAG_SHOW_UI | (tickReady() ? 0 : AudioManager.FLAG_PLAY_SOUND));
                    playTick();
                    ledCenter.showVolumeMeter();
                }
                if (gen != volumeRepeatGen) return; // 正在做的時候 stop 來過：不續排
                mainHandler.postDelayed(this, VOLUME_REPEAT_INTERVAL_MS);
            }
        };
        mainHandler.postDelayed(volumeRepeater, VOLUME_REPEAT_INTERVAL_MS);
    }
    private void stopVolumeRepeat() {
        volumeRepeatGen++; // 先關世代：正在排／正在行的舊 runnable 下次驗即停
        if (volumeRepeater != null) {
            mainHandler.removeCallbacks(volumeRepeater);
            volumeRepeater = null;
        }
    }
}



