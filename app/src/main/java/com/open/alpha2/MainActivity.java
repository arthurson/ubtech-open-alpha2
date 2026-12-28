package com.open.alpha2;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Build;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.ubtechinc.alpha.hardware.RobotWire;
import com.ubtechinc.alpha.hardware.HardwareVersion;
import com.ubtechinc.alpha.hardware.HardwareDirectManager;
import com.ubtechinc.alpha.hardware.LocalAlpha2Services;
import com.ubtechinc.alpha.hardware.ubx.UbxPlayer;

import java.util.Map;
import java.nio.charset.StandardCharsets;

/**
 * Open Alpha2 機器人面板的單一 Activity 宿主。
 *
 * 擁有整個程序唯一的 {@link RobotStub} 實例（與
 * Alpha2OpenSdk 脫鉤：機身無 alpha2services，所有舊 binder 調用誠實失敗；
 * 真正行硬件經 HardwareDirectManager／DirectLedController／Android 原生 API),
 * 初始化每個子系統，並回應來自 {@link HttpServer} 的每一個「/api/...」HTTP 呼叫。
 * 所有非同步硬體回呼都推送到 {@link EventBus}，使瀏覽器面板的 WebSocket 日誌即時更新。
 * 
 *
 * Activity 本身是一個小型原生狀態頁（面板網址、面板權杖，加上初始化提示），因為位於 http://<robot-ip>:8888/ 的 HTML 控制面板才是
 * init hints) because the HTML control panel at http://<robot-ip>:8888/ is the
 * actual UI.
 */
public class MainActivity extends Activity implements XiaozhiBridge.HostState, GestureCenter.Host {
    private static final String TAG = "MainActivity";

    static final String PREFS_NAME = "robotpanel";

    // 關機告別 TTS 已移除：所有關機路徑都只停播放，不會再講嘢。

    // 機身狀態頁配色：與 web panel 的 style.css 一致（--bg/--card-bg/--border/--text/
    // --muted/--accent/--err），令機身畫面與瀏覽器面板看落是同一個產品。
    private static final int UI_BG = 0xFFF5F7FA;
    private static final int UI_CARD = 0xFFFFFFFF;
    private static final int UI_BORDER = 0xFFE2E6EC;
    private static final int UI_TEXT = 0xFF1C2126;
    private static final int UI_MUTED = 0xFF6B7280;
    private static final int UI_ACCENT = 0xFF3B7DFF;
    private static final int UI_ACCENT_DOWN = 0xFF2563EB;
    private static final int UI_ERR = 0xFFDC2626;
    private static final int UI_ERR_BG = 0xFFFEF2F2;
    private static final int UI_ERR_BORDER = 0xFFFCA5A5;
    private static final int UI_TOKEN_BG = 0xFFF8FAFC;
    /** URL 同 password 用同一個字級、同一種字體。 */
    private static final float UI_VALUE_TEXT_SP = 32f;

    // (蹲下站起；停止語義不變，見 actionDirect.stopActionWithRecovery())。

    private RobotStub robot;
    private LocalAlpha2Services localServices;
    // 動作配樂由 UbxPlayer 內 voice 線負責（a/j/a/o 官方語義：與 clock 並行、
    // 槽位起播、b*timeBase 自停、切幀打斷），獨立於 currentMusicPlayer/currentRadioPlayer，
    // 不經 filler 循環/頻譜。
    private final UbxPlayer ubxPlayer = new UbxPlayer();
    // 三個共用上面同一個 ubxPlayer 實例 (servo 讀寫還在這裡直接用)。
    private ActionDirect actionDirect;
    private ActionsPackController actionsPackController;
    private ApkDownloadController apkDownloadController;
    private UbxApi ubxApi;
    private HttpServer httpServer;
    private RobotEventReceiver dynamicReceiver;

    // -- WiFi 指示燈 -----------------------------------------------
    private BroadcastReceiver panelUrlReceiver;
    private TextView panelLinkView;
    /** 機身畫面顯示面板 token（大字）／停用警告（見 updatePanelAuthDisplay）。 */
    private TextView panelAuthView;
    /** token 下面嗰行停用警告（啟用時收起）。 */
    private TextView panelAuthHintView;
    /** 密碼卡嘅 Copy 掣（同網址卡同一個樣式）。 */
    private Button panelAuthCopyBtn;
    /** web panel 改／清 token 時即時更新機身畫面（onResume 註冊、onPause 取消）。 */
    private SharedPreferences.OnSharedPreferenceChangeListener panelAuthPrefListener;
    private String currentPanelUrl;
    private final CameraController cameraController = new CameraController();
    private final AudioController audioController = new AudioController();
    private final AudioPlaybackController audioPlaybackController = new AudioPlaybackController();
    private MicCenter micCenter;
    private GestureCenter gestureCenter;
    private MusicController musicController;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** 開機 15s 後試播開機語音。field 化方便 onDestroy removeCallbacks。 */
    private final Runnable bootVoiceRunnable = new Runnable() {
        @Override public void run() {
            if (sInstance == null || xiaozhiBridge == null) return;
            xiaozhiBridge.maybeBootVoice("startup");
        }
    };

    static final long MIC_HOLD_ENFORCER_INTERVAL_MS = 2000;

    /** 完全取代悠聊 APK (com.ubtech.iflytekmix) 用的中文語意配對引擎
     *  實例。在 onCreate() 建立一次 (只持有 Context, 不碰 AIDL, 沒有初始化順序問題),
     *  真正的 1000 條資料就到 handleSemanticMatch() 第一次被叫才讀 assets - 見
     *  SemanticMatcherZh 本身的 lazy-load 設計。 */
    private SemanticMatcherZh semanticMatcherZh;

    /** 完全取代 AlphaEnglishChat APK
     *  (com.ubtechinc.alphaenglishchat) 用的英文語意配對引擎實例, 和 semanticMatcherZh
     *  屬於同一套機制、獨立資料 (1000 條英文問法, 見 SemanticMatcherEn)。
     *  哪句用哪個 matcher 由 SemanticCenter 根據對話語言／輸入文字決定
     *  (見 handleSemanticMatch), 靠內容判斷更可靠。 */
    private SemanticMatcherEn semanticMatcherEn;

    /** 西班牙文語意配對引擎實例, 和中英文版同一套機制、獨立資料
     *  (semantic_es.json, 見 SemanticMatcherEs)。
     *  哪句用哪個 matcher 由 SemanticCenter 根據對話語言／輸入文字決定
     *  (見 handleSemanticMatch), 靠內容判斷更可靠。 */
    private SemanticMatcherEs semanticMatcherEs;

    /** 法文語意配對引擎實例, 和其他語言版同一套機制、獨立資料
     *  (semantic_fr.json, 見 SemanticMatcherFr, 第一版是空庫骨架)。
     *  哪句用哪個 matcher 由 SemanticCenter 根據對話語言／輸入文字決定
     *  (見 handleSemanticMatch), 靠內容判斷更可靠。 */
    private SemanticMatcherFr semanticMatcherFr;

    /** 日文語意配對引擎實例, 和其他語言版同一套機制、獨立資料
     *  (semantic_ja.json, 見 SemanticMatcherJa: 86 ACTION＋200 日常 CHAT)。
     *  哪句用哪個 matcher 由 SemanticCenter 根據對話語言／輸入文字決定
     *  (見 handleSemanticMatch), 靠內容判斷更可靠。 */
    private SemanticMatcherJa semanticMatcherJa;

    /** 德文／意大利文／葡萄牙文／韓文／俄文語意配對引擎實例, 和其他語言版
     *  同一套機制、獨立資料 (semantic_de/it/pt/ko/ru.json, 見對應 Matcher:
     *  目前是空庫骨架，內容後加)。接線與其他五語一樣，免內容到了再改接線。 */
    private SemanticMatcherDe semanticMatcherDe;
    private SemanticMatcherIt semanticMatcherIt;
    private SemanticMatcherPt semanticMatcherPt;
    private SemanticMatcherKo semanticMatcherKo;
    private SemanticMatcherRu semanticMatcherRu;

    /** Vosk 離線 ASR controller (語音 tab)。單例，onCreate 起，
     *  onDestroy 停。Model 放 sdcard 自動偵測，見 VoskController。 */
    private VoskController vosk;

    /** 本地 LLM（MNN-LLM）controller：離線對話＋llm/* API。 */
    private LocalLlmController localLlm;

    private RingtoneCenter ringtoneCenter;

    private ChestQuery chestQuery;
    private ChestUpgrade chestUpgrade;
    private ServoUpgrade servoUpgrade;
    private BatteryUpgrade batteryUpgrade;

    /** PIR 事件 static 縫 (RobotEventReceiver／onDirectChestFrame 入口，簽名不變)：
     *  轉交 SonarCenter；sInstance／sonarCenter 任一
     *  null 即 no-op——onCreate 同一 thread 先後建構（sonarCenter 遲過
     *  registerDynamicReceiver），起動那幾 ms 內的 PIR edge 會遺失，行為與其他
     *  center 的 null-guard 一致。非阻塞約束見 SonarCenter.onPirStateReceived。 */
    static void onPirStateReceived(final boolean triggered) {
        final MainActivity m = sInstance;
        if (m == null || m.sonarCenter == null) {
            return;
        }
        m.sonarCenter.onPirStateReceived(triggered);
    }

    private TtsCenter ttsCenter;

    private LedCenter ledCenter;
    private SemanticCenter semanticCenter;
    private DeviceStatus deviceStatus;
    private XiaozhiBridge xiaozhiBridge;
    private ApiDispatcher apiDispatcher;
    private SpeechCenter speechCenter;
    private SonarCenter sonarCenter;
    private GamepadCenter gamepadCenter;
    private WalkCenter walkCenter;
    private PolicyCenter policyCenter;
    private FallRecoveryCenter fallRecoveryCenter;

    // -- XiaozhiBridge.HostState (宿主縫)：TTS 兩法轉交 SpeechCenter，sonar 四法
    // 轉交 SonarCenter（delegate＋null-guard；MCP 4 tool 經這裡照讀）。 --
    @Override public boolean isRobotTtsSpeaking() { return speechCenter != null && speechCenter.isRobotTtsSpeaking(); }
    @Override public long getLastSpeechStopAtMs() { return speechCenter != null ? speechCenter.getLastSpeechStopAtMs() : 0L; }
    @Override public int getSonarDistanceCm() { return sonarCenter != null ? sonarCenter.getSonarDistanceCm() : -1; }
    @Override public int getSonarThreshold() { return sonarCenter != null ? sonarCenter.getSonarThreshold() : 30; }
    @Override public int getPirTriggeredState() { return sonarCenter != null ? sonarCenter.getPirTriggeredState() : -1; }
    @Override public void applySonarThreshold(int distanceCm) {
        if (sonarCenter != null) sonarCenter.applySonarThreshold(distanceCm);
    }
    private CameraApi cameraApi;
    private VideoCenter videoCenter;
    private VoskApi voskApi;
    private LlmApi llmApi;
    private FaceTrackCenter faceTrackCenter;
    private ColorTrackCenter colorTrackCenter;
    private ObjectTrackCenter objectTrackCenter;

    // RobotEventReceiver 沒有 constructor/field 拿到 outer
    // MainActivity instance (它一直只經 EventBus 靜態方法送 event, 不認識
    // MainActivity 本身), 但 sonar_obstacle 的 LED 指示邏輯 (applyObstacleIndicator,
    // sonarThresholdCm) 全部是 instance-level, 靠著 robot 這個 AIDL 連線。加一個
    // static instance reference, 在 onCreate/onDestroy set/clear, 讓
    // RobotEventReceiver 可以經 MainActivity.getSonarThresholdCm() /
    // MainActivity.onSonarDistanceReceived() 這兩個 static bridge 方法接回
    // instance 邏輯 (static 簽名不變轉交),
    // 而不用將 RobotEventReceiver 的 constructor 簽名擴大 (這樣會
    // 影響到整個 registerDynamicReceiver() 的 new RobotEventReceiver() call 位)。
    private static volatile MainActivity sInstance;

    /**
     * 開機站姿／START 握手完成之前，不接受外部 servo 指令。
     *
     * <p>機械人死機／reboot 後，舊瀏覽器 tab 可能仍有 IK 動畫在這裡排隊；
     * 如果新 process 一開 HTTP server 就照收，會將上一次 IK 的 pose 當成
     * 新指令，機械人就會「自己硬做回之前既動作」。boot 期間擋住 servo/all
     * 與 servo/one，等站姿穩定先放行。</p>
     */
    private static volatile boolean bootServoReady = false;

    static boolean isBootServoReady() { return bootServoReady; }

    /** SONAR_DISTANCE_ACTION 觸發的 broadcast 未到之前, RobotEventReceiver 都要知道
     *  現在的門檻才計得到 "triggered"。沒 instance／sonarCenter (例如 Activity
     *  未起好/已destroy 中間那段窗口) 就當沒門檻, 不會誤判 triggered。 */
    static int getSonarThresholdCm() {
        MainActivity m = sInstance;
        return (m != null && m.sonarCenter != null) ? m.sonarCenter.getSonarThreshold() : 30;
    }

    /** RobotEventReceiver 收到 SONAR_DISTANCE_ACTION 之後的入口 (正本在
     *  SonarCenter#onSonarDistanceReceived)：轉交；
     *  沒 instance／sonarCenter 就悄悄地不做事。 */
    static void onSonarDistanceReceived(int distanceCm, boolean triggered) {
        MainActivity m = sInstance;
        if (m == null || m.sonarCenter == null) {
            return;
        }
        m.sonarCenter.onSonarDistanceReceived(distanceCm, triggered);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Android 關機途中被 ActivityManager 重啟：胸板 0x02 已經令機械人坐低，
        // 唔可以再行一次開機流程送 0x03 站姿（否則會坐低→企返起身→斷電）。
        if (PowerControl.isShutdownInProgress(this)) {
            Log.i(TAG, "shutdown in progress: skip startup (no boot standup)");
            finish();
            return;
        }
        // 機身狀態頁用自訂卡片標題；不要系統 ActionBar 再顯示一次 "Open Alpha2"
        //（與下面個標題重複，亦與 web panel 的卡片式排版不一致）。
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        sInstance = this;
        // 開機站姿／START 握手完成之前，先擋住外部 servo 指令。
        // 必須在 initRobot() 起 HTTP server 之前設 false（Activity 重建時
        // static 可能仍然是上一次的 true）。
        bootServoReady = false;
        installCrashRestartHandler();
        Log.i(TAG, "MIC fw: " + SysProps.hardwareVersion() + " (ro.hardware.version)");
        Log.i(TAG, "hardware variant: " + (HardwareVersion.is2Mic()
                ? "alpha2_10002 (2-mic, Android 4.4.2)"
                : "alpha2_10005 (5-mic)"));

        // LedCenter/RingtoneCenter 在這裡建立（不等 initRobot），因為下面
        // registerWifiLedReceiver() 立即就要用。兩個都只需要 Context/
        // mainHandler，無其他依賴，提早建構行為不變。
        ringtoneCenter = new RingtoneCenter(this);
        ledCenter = new LedCenter(this, mainHandler, ringtoneCenter);
        musicController = new MusicController(this);
        registerDynamicReceiver();
        ledCenter.registerWifiLedReceiver();
        initRobot();
        // pure-direct：10005 胸/頭 ttyS1/ttyS3 + libhead_led.so JNI；
        // 10002 胸/頭 ttySAC0/ttySAC1 + 頭板 MCU 串口 LED。
        // 機身已無 alpha2services，無 binder fallback，失敗直接報錯。
        localServices = new LocalAlpha2Services(this);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    boolean direct = localServices.start();
                    Log.i(TAG, "LocalAlpha2Services direct=" + direct + " (pure-direct, no alpha2services fallback)");
                    // 官方開機流程（參考 Alpha2Services v1.1.7.3）：
                    //   官方 MainService initThread 一綁好串口就 robotStandup() 發固定站姿
                    //   （零檔案依賴），~5s 後才由 ChestStartThread 發 cmd 0x01 START、
                    //   queryChargePlay 發 cmd 0x35[2]（見 ActionDirect.officialBootStandup）。
                    // 這裡照跟，但加防護：
                    //   1. 等胸板串口 ready：開機初期 /dev/ttyS1 可能未 ready，每 1s 重試
                    //      tryEnableDirect()（官方 ChestStartThread 都是輪詢等串口），最多 30s；
                    //   2. 不再播「蹲下站起」ubx 伸展——那個是檔案依賴多幀動畫，靜默失敗
                    //      會卡住站不起身；官方做法是一發固定站姿，可靠得多。
                    HardwareDirectManager dm = HardwareDirectManager.get(MainActivity.this);
                    long deadline = System.currentTimeMillis() + 30000;
                    while (!dm.chest().isAvailable() && System.currentTimeMillis() < deadline) {
                        dm.tryEnableDirect();
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    if (!dm.chest().isAvailable()) {
                        Log.w(TAG, "official boot standup skipped: chest serial unavailable after 30s");
                        return;
                    }
                    if (PowerControl.isShutdownInProgress(MainActivity.this)) {
                        Log.i(TAG, "official boot standup skipped: shutdown in progress");
                        return;
                    }
                    boolean stood = actionDirect.officialBootStandup();
                    Log.i(TAG, "official boot standup sent=" + stood);
                    // 跟 1.1.7.3 次序：站姿 → 等 5s → 0x1D 對時 → 0x01 START
                    // → 0x33 胸板版本 → 0x35[2]。
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    // 開機對時：胸板 RTC → Android。放喺電池 warm-up 之前，
                    // 免得時鐘一跳令 warm-up 嘅 wall-clock deadline 即時過期。
                    try {
                        ChestClockSync.run(getApplicationContext(), chestQuery);
                    } catch (Throwable t) {
                        Log.w(TAG, "chest clock sync failed", t);
                    }
                    if (stood) {
                        dm.chest().sendStart();
                        chestQuery.queryFirmwareVersion(1500L);
                        dm.chest().queryChargePlay();
                    }
                    // 握手完成（或失敗）先放行外部 servo 指令；下面電池 warm-up 純讀。
                    bootServoReady = true;
                    // 電池固件 warm-up：智能電池 UART 閒置會睡（深睡實測要 poke
                    // ~10 下先醒）。開機熱身：第一輪 10s，不得隔 2s 再一輪 4s，
                    // 之後面板／API 一問即回。純讀，失敗不影響開機。
                    try {
                        String batteryFwWarm = chestQuery.queryBatteryVersion(10000);
                        if (batteryFwWarm == null) {
                            Thread.sleep(2000);
                            batteryFwWarm = chestQuery.queryBatteryVersion(4000);
                        }
                        Log.i(TAG, "battery fw warm-up: " + batteryFwWarm);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } catch (Throwable t) {
                        Log.w(TAG, "battery fw warm-up failed", t);
                    }
                } finally {
                    // 站姿／握手完成（或失敗）先放行外部 servo 指令。
                    bootServoReady = true;
                }
            }
        }, "LocalServicesInit").start();
        mainHandler.postDelayed(bootVoiceRunnable, 15000);
        semanticMatcherZh = new SemanticMatcherZh(this);
        semanticMatcherEn = new SemanticMatcherEn(this);
        semanticMatcherEs = new SemanticMatcherEs(this);
        semanticMatcherFr = new SemanticMatcherFr(this);
        semanticMatcherJa = new SemanticMatcherJa(this);
        semanticMatcherDe = new SemanticMatcherDe(this);
        semanticMatcherIt = new SemanticMatcherIt(this);
        semanticMatcherPt = new SemanticMatcherPt(this);
        semanticMatcherKo = new SemanticMatcherKo(this);
        semanticMatcherRu = new SemanticMatcherRu(this);
        // Vosk 熔斷 —— vosk-android minSdk 21，API 19 機（這個 APK 要
        // 裝到 4.4）絕對不可以碰 org.vosk.*（native/JNA 即崩潰）。19 機 vosk
        // 維持 null，所有 vosk/* endpoint 經 VoskApi.voskOrError() 回清晰錯誤。
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            try {
                vosk = new VoskController(this);
            } catch (Throwable e) {
                Log.w(TAG, "VoskController init failed", e);
            }
        } else {
            Log.i(TAG, "Vosk disabled: need API 21+, this device is API "
                    + android.os.Build.VERSION.SDK_INT);
        }
        // Android TTS 層在 TtsCenter 建構 (vosk 之後起，等 listener 會用到
        // vosk pause/resume)。null = 用機身目前預設引擎。
        ttsCenter = new TtsCenter(this, vosk);
        ttsCenter.initAndroidTts(null);
        localLlm = new LocalLlmController(this);
        localLlm.autoLoadLastModel();
        // LLM 生成期間暫停 Vosk decode，RK3288 兩樣一齊跑會積 backlog。
        if (vosk != null) {
            final LocalLlmController llmForAsr = localLlm;
            vosk.setBusyProbe(new VoskController.BusyProbe() {
                @Override
                public boolean isBusy() {
                    return llmForAsr.isGenerating();
                }
            });
        }
        llmApi = new LlmApi(localLlm);
        semanticCenter = new SemanticCenter(semanticMatcherZh, semanticMatcherEn, semanticMatcherEs, semanticMatcherFr, semanticMatcherJa,
                semanticMatcherDe, semanticMatcherIt, semanticMatcherPt, semanticMatcherKo, semanticMatcherRu, actionDirect, ttsCenter);
        semanticCenter.setLocalLlm(localLlm);
        // Vosk 成句直通本地 LLM：唔經 WebSocket→WebView→HTTP 來回，減一截延遲。
        // 未載入 LLM／未 ready 時 canHandle=false，前端照行原本 semantic_simulate。
        if (vosk != null) {
            vosk.setFinalListener(new VoskController.FinalListener() {
                @Override
                public boolean canHandle(String text) {
                    return semanticCenter != null && semanticCenter.canHandleAsrDirect(text);
                }

                @Override
                public void handle(String text) {
                    if (semanticCenter != null) semanticCenter.handleAsrDirect(text);
                }
            });
        }
        // 開機空閒時預熱 Android TTS 目前語言（第一次 Google TTS voice init 實測
        // 約 3.6s）；Vosk 稍後開始聽時 VoskApi 亦會再叫一次（已預熱就即刻返回）。
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (semanticCenter != null) semanticCenter.warmUpVoiceTts();
            }
        }, 4000);
        deviceStatus = new DeviceStatus(this, mainHandler, actionDirect, ubxPlayer, ttsCenter);
        // sticky broadcast 註冊時機不敏感。
        deviceStatus.registerBatteryReceiver();
        cameraApi = new CameraApi(this, cameraController, ringtoneCenter);
        // 機端錄影 mp4（MediaRecorder＋CameraController 交接；經 CameraApi 薄 delegate
        // 暴露 camera/video/*，放 cameraApi 之後、dispatcher 之前）。
        videoCenter = new VideoCenter(this, cameraController);
        cameraApi.setVideoCenter(videoCenter);
        // Android 內置人臉追蹤（framework FaceDetector，零依賴；經 CameraApi 薄 delegate
        // 暴露 face/track/*，見 FaceTrackCenter javadoc）。要 ubxApi（servo cmd05）
        // ＋cameraController（預覽幀），放 cameraApi 之後、dispatcher 之前。
        faceTrackCenter = new FaceTrackCenter(cameraController, ubxApi);
        cameraApi.setFaceTrackCenter(faceTrackCenter);
        // 純 Java 顏色追蹤（HSV＋最大 blob，零依賴；與人臉追蹤互斥，見 CameraApi）。
        colorTrackCenter = new ColorTrackCenter(cameraController, ubxApi);
        cameraApi.setColorTrackCenter(colorTrackCenter);
        // 純 Java 物件追蹤（框選目標＋模板匹配，零依賴；與人臉／顏色追蹤互斥，見 CameraApi）。
        objectTrackCenter = new ObjectTrackCenter(cameraController, ubxApi);
        cameraApi.setObjectTrackCenter(objectTrackCenter);
        // 顏色行路跟要 ActionDirect：initRobot()（line 224）起得早過這裡，
        // 的時候 Center 還是 null 注入不到，這裡兩邊齊先後補（之前擺 initRobot
        // 裡面永遠跳過——行路跟不動得頭動就是這樣來的）。
        if (actionDirect != null) {
            try { colorTrackCenter.setActionDirect(actionDirect); } catch (Throwable ignored) {}
            try { faceTrackCenter.setActionDirect(actionDirect); } catch (Throwable ignored) {}
            try { objectTrackCenter.setActionDirect(actionDirect); } catch (Throwable ignored) {}
        }
        // Sonar＋PIR sensors 包：只需要 ledCenter (紫燈指示)，在 xiaozhiBridge 之前起——
        // MCP sensors 4 tool 經 ctor 取得 (斷 cycle：PIR 推送
        // uplink 經下面 setUplink 後補，見 SonarCenter javadoc 縫設計)。
        sonarCenter = new SonarCenter(this, ledCenter);
        // 小智包 (HTTP API/mic/activation/vision/MCP/mute 鍵開關)：collaborator 齊在這裡起。
        // xiaozhiClient/xiaozhiAudioController/xiaozhiConfig 由它擁有。
        // 起在 voskApi 之前——voskStart() 後開搶 mic 要經它。
        // (sonarCenter 放最尾傳入；這裡建好才可用。)
        xiaozhiBridge = new XiaozhiBridge(this, mainHandler, actionDirect, audioCenter,
                robot, ttsCenter, vosk, cameraController, ledCenter, this, sonarCenter);
        // PIR 推送 uplink 後補 (同一個 onCreate thread，httpServer 起之前一定到；
        // 未補前的 PIR edge 照存 state、push 跳過)。
        sonarCenter.setUplink(xiaozhiBridge);
        micCenter = new MicCenter(robot, ledCenter, audioController, audioPlaybackController, this);
        // (apiDispatcher 那次一起傳入；這裡建好才可用。)
        // 手勢包 (head pad + 音量連發 + 雙鍵總停)：actionDirect/audioCenter 齊在這裡起 (initRobot 之後)。
        gestureCenter = new GestureCenter(this, mainHandler, ledCenter, ringtoneCenter,
                actionDirect, audioCenter, this);
        gestureCenter.start();
        voskApi = new VoskApi(vosk, xiaozhiBridge, semanticCenter);
        // TTS orchestration 包 (speech/tts＋stop＋總停)：要 xiaozhiBridge
        // (經 stopSpeechPlayback 停小智管道)，放 voskApi 之後、dispatcher 之前。
        speechCenter = new SpeechCenter(ttsCenter, vosk, xiaozhiBridge);
        // FUNCTION 真執行後補（避開建構順序 cycle：semanticCenter 早過
        // deviceStatus/cameraApi/speechCenter 起，這裡先齊人）。
        semanticCenter.setAudioCenter(audioCenter);
        semanticCenter.setDeviceStatus(deviceStatus);
        semanticCenter.setCameraApi(cameraApi);
        semanticCenter.setSpeechStopHost(this);
        semanticCenter.setAppContext(this);
        semanticCenter.setPrefs(getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE));
        // (sonarCenter 已在上面 xiaozhiBridge 之前建好；
        // dispatcher 放最尾。)
        // BT 手柄／鍵盤包（要 actionDirect＋ubxApi＋deviceStatus，A 端物理鍵＋B 端
        // HTTP 共用同一套映射，見 GamepadCenter；放 dispatcher 之前）。
        gamepadCenter = new GamepadCenter(this, actionDirect, ubxApi, ubxPlayer, deviceStatus,
                audioCenter, ringtoneCenter, ledCenter, speechCenter, cameraApi, sonarCenter,
                xiaozhiBridge, voskApi);
        // 按住向前行／向後行（步態 assets/gait/walk_fwd.json＋walk_back.json，源自 .ubx）；手柄 walk:* 映射與 HTTP walk/* 共用。
        walkCenter = new WalkCenter(this, ubxPlayer);
        gamepadCenter.attachWalkCenter(walkCenter);
        // 顏色／人臉／物件追蹤行路跟：前進／後退用 WalkCenter 連續步態（hold／release），要等 walkCenter 起好先掛入。
        if (colorTrackCenter != null) {
            try { colorTrackCenter.setWalkCenter(walkCenter); } catch (Throwable ignored) {}
        }
        if (faceTrackCenter != null) {
            try { faceTrackCenter.setWalkCenter(walkCenter); } catch (Throwable ignored) {}
        }
        if (objectTrackCenter != null) {
            try { objectTrackCenter.setWalkCenter(walkCenter); } catch (Throwable ignored) {}
        }
        // ONNX policy（policies/<name>/policy.onnx＋manifest.json；預設 dry-run 排練）。
        policyCenter = new PolicyCenter(this, ubxPlayer, deviceStatus);
        // 跌倒自己起身看門狗（app 層，獨立於 policy 會話；開關記在 SharedPreferences，
        // 預設關）。用內建 BackStand／FrontStand 動作，不必 policy；policyCenter 只用來讓路。
        fallRecoveryCenter = new FallRecoveryCenter(this, deviceStatus, ubxPlayer, actionDirect, policyCenter, ubxApi);
        // 顏色／人臉／物件追蹤行路跟：跌低要全部停指令、等看門狗起身，起身後自動繼續（要等 fallRecoveryCenter 起好先掛入）。
        if (colorTrackCenter != null) {
            try { colorTrackCenter.setFallMonitor(fallRecoveryCenter); } catch (Throwable ignored) {}
        }
        if (faceTrackCenter != null) {
            try { faceTrackCenter.setFallMonitor(fallRecoveryCenter); } catch (Throwable ignored) {}
        }
        if (objectTrackCenter != null) {
            try { objectTrackCenter.setFallMonitor(fallRecoveryCenter); } catch (Throwable ignored) {}
        }
        // 低電量保護（DeviceStatus 偵測電量：≤10% 省電、≤5% 關機、充電回復；這裡負責停各個 Center）。
        // 全部 null-guard＋各自 try/catch；在 DeviceStatus 的 worker 線程跑，不是 main thread。
        deviceStatus.setLowBatteryHooks(new DeviceStatus.LowBatteryHooks() {
            @Override public void onMotionLock() {
                // ≤10% 進省電前：停追蹤／行路 follower／行路／policy（舵機層已被 MotionLock 擋住，這裡停埋上層迴圈）。
                if (faceTrackCenter != null) { try { faceTrackCenter.stop(); } catch (Throwable ignored) {} }
                if (colorTrackCenter != null) { try { colorTrackCenter.stop(); } catch (Throwable ignored) {} }
                if (objectTrackCenter != null) { try { objectTrackCenter.stop(); } catch (Throwable ignored) {} }
                if (walkCenter != null) { try { walkCenter.stopNow(); } catch (Throwable ignored) {} }
                if (policyCenter != null) { try { policyCenter.stopResponse(); } catch (Throwable ignored) {} }
            }
        });
        // dispatcher 包全部上面 controller (+speechCenter 做 Host；sensorState
        // 繼續經 this——TTS／sonar 全部轉交給對應 center；servo/sonar 直調
        // sonarCenter)。
        // 放最尾——要等齊所有 collaborator (上面 speechCenter 最遲)。
        apiDispatcher = new ApiDispatcher(this, speechCenter, this, actionDirect, ubxApi, chestQuery,
                chestUpgrade, servoUpgrade, batteryUpgrade, ttsCenter, voskApi, llmApi, ledCenter, semanticCenter, deviceStatus,
                cameraApi, audioCenter, ringtoneCenter, micCenter, robot,
                ubxPlayer, musicController, localServices, sonarCenter, actionsPackController,
                apkDownloadController, gamepadCenter, walkCenter, policyCenter, fallRecoveryCenter);
        // YouTube Music MCP tool 與面板 HTTP 共用 dispatcher 內嗰個單例 controller。
        xiaozhiBridge.setYouTubeMusic(apiDispatcher.youTubeMusic());

        // 播歌指示燈（disco 開住播歌）與「小智已連線」燈共用胸口同一盞 mute 燈，
        // 由 XiaozhiBridge 做 OR。起在 xiaozhiBridge 之後。
        ledCenter.setMuteLedSink(new LedCenter.MuteLedSink() {
            @Override
            public void applyMuteLed(boolean litByMusic) {
                xiaozhiBridge.applyMuteLedByMusic(litByMusic);
            }
        });
        // LED tab 靜音按鈕 mirror：跟胸口 mute 燈有效態（小智 OR 播歌），播歌開 disco
        // 的時候按鈕即轉紅，不必靠使用者手按先轉色。
        ledCenter.setMuteStateQuery(new LedCenter.MuteStateQuery() {
            @Override
            public boolean isMuteLit() {
                try {
                    return xiaozhiBridge.isMuteLedLit();
                } catch (Throwable t) {
                    return false;
                }
            }
        });

        // 僅支援純 HTTP。曾嘗試 TLS／HTTPS（自簽憑證），讓 getUserMedia() 可用於
        // 對講機麥克風功能，但此裝置上的瀏覽器在第一次載入頁面之後，反覆拒絕新的
        // TLS 連線，並出現「SSLHandshakeException: Handshake failed /
        // certificate unknown」（見 2017-01-01 工作階段的 logcat）——每個新的
        // WebSocket／keep-alive 連線都會重新執行 TLS 握手，而自簽憑證的信任例外
        // 並未可靠地延續，因此即使 HTTP API 呼叫本身成功，WebSocket 串流（accel、
        // uuid、wakeup 等）仍會間歇性中斷。與其對抗瀏覽器的憑證信任行為，不如直
        // 接移除 TLS 支援——對講機（需要安全情境）在 UI 中永久維持停用（見
        // app-mic.js），其餘一切在純 HTTP／WS 下都能穩定運作。
        String ip = deviceStatus.getWifiIp();

        httpServer = new HttpServer(getAssets(), new HttpServer.ApiHandler() {
            @Override
            public HttpServer.ApiResponse handle(String path, Map<String, String> query, String method, String body,
                    Map<String, String> headers) {
                // 實驗 tab 面板 token 中央閘口（見 PanelAuth：opt-in，預設關＝全開；
                // 啟用後整個面板上鎖：全部 /api/* 都要 token（Bearer header 主，
                // panel_token query 為 img／ws fallback），僅 system/auth/*
                //（解鎖入口）開放；靜態頁不經這裡，維持開放；ws／stream 各自閘）。
                if (!PanelAuth.isOpenApi(path)) {
                    HttpServer.ApiResponse gate = PanelAuth.requireAuth(MainActivity.this, query, headers);
                    if (gate != null) return gate;
                }
                // 「/api/alpha2/...」交給原始的 Alpha2RobotApi 分派（handleApi，下方未變
                // 動）。「/api/system/...」是一個小型命名空間，用於與機器人 SDK 本身無關
                // 的事項。
                if (path.startsWith("direct/")) {
                    return apiDispatcher.handleDirectApi(path.substring(7), query, method, body);
                }
                if (path.startsWith("alpha2/")) {
                    return apiDispatcher.handleApi(path.substring(7), query, method, body);
                }
                if (path.startsWith("system/")) {
                    return apiDispatcher.handleSystemApi(path.substring(7), query, method, body, headers);
                }
                if (path.startsWith("xiaozhi/")) {
                    return xiaozhiBridge.handleXiaozhiApi(path.substring(8), query, method, body);
                }
                // Back-compat: requests with no backend prefix (older cached browser
                // tab) fall through to the Alpha2 dispatch.
                return apiDispatcher.handleApi(path, query, method, body);
            }
        }, new HttpServer.StreamHandler() {
            @Override
            public void handle(String path, Map<String, String> query, java.net.Socket socket,
                    Map<String, String> headers) throws java.io.IOException {
                handleStream(path, query, socket, headers);
            }
        }, new HttpServer.RawUploadHandler() {
            @Override
            public HttpServer.ApiResponse handle(String path, Map<String, String> query, byte[] body,
                    Map<String, String> headers) {
                return handleUpload(path, query, body, headers);
            }
        });
        // /ws 升級前閘口（瀏覽器 WebSocket 設不到 header，驗 Bearer 或 panel_token query；
        // 未啟用即放行；靜態頁不經這裡）。
        httpServer.setWsAuthGate(new HttpServer.WsAuthGate() {
            @Override
            public HttpServer.ApiResponse check(String path, Map<String, String> query,
                    Map<String, String> headers) {
                return PanelAuth.requireAuth(MainActivity.this, query, headers);
            }
        });
        // 預設啟用面板 token（首次自動產生，機身畫面顯示）；必須在 server 開始收請求之前。
        // token 未能可靠落盤就不開 server：否則空 token 會被當成「未啟用」，控制 API 全開（fail-open）。
        if (PanelAuth.ensureInitialized(this)) {
            httpServer.start();
        } else {
            Log.e(TAG, "PanelAuth init failed (token not persisted): HTTP control server NOT started");
            Toast.makeText(this, "面板認證初始化失敗，HTTP 面板未啟動 / Panel auth init failed, HTTP panel not started",
                    Toast.LENGTH_LONG).show();
        }
        String scheme = "http";

        // 裝置上的螢幕「不會」以 WebView 鏡像 HTML 控制面板——該做法在此裝置的
        // WebView 版本上，CSS／JS 渲染不可靠（版面空白／破碎、按鈕一直停用）。位
        // 於 http://<robot-ip>:8888/ 的 HTML 面板才是真正的 UI；此畫面是原生的狀
        // 態顯示，告訴使用者要將瀏覽器指向哪裡，以及要輸入哪個面板密碼。它刻意沿
        // 用網頁面板的淺色卡片配色與字型排印（見 style.css），使兩者不致
        // panelUrl/linkView 為成員變量並隨網絡變化自動更新
        currentPanelUrl = scheme + "://" + ip + ":" + HttpServer.PORT + "/";

        if (Build.VERSION.SDK_INT >= 21) {
            getWindow().setStatusBarColor(UI_ACCENT);
        }

        ScrollView scrollView = new ScrollView(this);
        scrollView.setBackgroundColor(UI_BG);
        scrollView.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(UI_BG);
        root.setPadding(dp(18), dp(18), dp(18), dp(24));

        TextView titleView = new TextView(this);
        titleView.setText("Open Alpha2");
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        titleView.setTextColor(UI_TEXT);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(titleView);

        TextView subtitleView = new TextView(this);
        subtitleView.setText("請以同一網絡上的瀏覽器開啟以下網址\n"
                + "Open this URL in a browser on the same network");
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        subtitleView.setTextColor(UI_MUTED);
        subtitleView.setLineSpacing(dp(2), 1f);
        subtitleView.setPadding(0, dp(4), 0, dp(14));
        root.addView(subtitleView);

        // ---- 面板網址 card：label → 數值 → Copy 掣 ----
        LinearLayout urlCard = makeCard();
        urlCard.addView(makeCardLabel("面板網址 · PANEL URL"));

        panelLinkView = new TextView(this);
        panelLinkView.setText(currentPanelUrl);
        panelLinkView.setTextSize(TypedValue.COMPLEX_UNIT_SP, UI_VALUE_TEXT_SP);
        panelLinkView.setTextColor(UI_ACCENT);
        panelLinkView.setTypeface(Typeface.DEFAULT_BOLD);
        panelLinkView.setGravity(Gravity.CENTER);
        panelLinkView.setPadding(dp(12), dp(16), dp(12), dp(16));
        panelLinkView.setBackground(makeRoundedRect(UI_TOKEN_BG, UI_BORDER, 10));
        panelLinkView.setLineSpacing(dp(4), 1f);
        urlCard.addView(panelLinkView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button copyUrlBtn = makePrimaryButton("複製 / Copy");
        View.OnClickListener copyAction = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String urlToCopy = currentPanelUrl != null ? currentPanelUrl : ("http://" + deviceStatus.getWifiIp() + ":" + HttpServer.PORT + "/");
                ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("Alpha2 panel URL", urlToCopy));
                    Toast.makeText(MainActivity.this, "已複製網址 / URL copied", Toast.LENGTH_SHORT).show();
                }
            }
        };
        panelLinkView.setOnClickListener(copyAction);
        copyUrlBtn.setOnClickListener(copyAction);
        urlCard.addView(makeCardActionRow(copyUrlBtn));
        root.addView(urlCard);

        // ---- 面板密碼 card：同樣係 label → 數值 → Copy 掣，字體／字級同 URL 一致 ----
        final View.OnClickListener copyTokenAction = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String token = PanelAuth.currentTokenOrEmpty(MainActivity.this);
                if (token.isEmpty()) return;
                ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("Alpha2 panel password", token));
                    Toast.makeText(MainActivity.this, "已複製面板密碼 / Panel password copied", Toast.LENGTH_SHORT).show();
                }
            }
        };

        LinearLayout authCard = makeCard();
        authCard.addView(makeCardLabel("面板密碼 · PANEL PASSWORD"));

        panelAuthView = new TextView(this);
        panelAuthView.setGravity(Gravity.CENTER);
        panelAuthView.setTextSize(TypedValue.COMPLEX_UNIT_SP, UI_VALUE_TEXT_SP);
        panelAuthView.setTypeface(Typeface.DEFAULT_BOLD);
        panelAuthView.setTextColor(UI_ACCENT);
        panelAuthView.setPadding(dp(12), dp(16), dp(12), dp(16));
        panelAuthView.setBackground(makeRoundedRect(UI_TOKEN_BG, UI_BORDER, 10));
        panelAuthView.setLineSpacing(dp(4), 1f);
        panelAuthView.setOnClickListener(copyTokenAction);
        authCard.addView(panelAuthView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        panelAuthHintView = new TextView(this);
        panelAuthHintView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        panelAuthHintView.setTextColor(UI_MUTED);
        panelAuthHintView.setGravity(Gravity.CENTER);
        panelAuthHintView.setPadding(0, dp(8), 0, 0);
        panelAuthHintView.setLineSpacing(dp(2), 1f);
        panelAuthHintView.setVisibility(View.GONE);
        authCard.addView(panelAuthHintView);

        panelAuthCopyBtn = makePrimaryButton("複製 / Copy");
        panelAuthCopyBtn.setOnClickListener(copyTokenAction);
        authCard.addView(makeCardActionRow(panelAuthCopyBtn));

        root.addView(authCard);
        updatePanelAuthDisplay();

        scrollView.addView(root);
        setContentView(scrollView);
        // Theme.Material.Light 預設有 ActionBar；requestWindowFeature(FEATURE_NO_TITLE)
        // 只保證沒有標題，不一定拆走 ActionBar，所以再明確 hide 一次。
        if (getActionBar() != null) getActionBar().hide();

        Log.i(TAG, "Open Alpha2 - reachable at " + scheme + "://" + ip
                + ":" + HttpServer.PORT + "/ from any browser on the same network");
        registerPanelUrlReceiver();

        // pure-direct: 「頭部降噪」預設常開，經 DirectHeadController 直發 /dev/ttyS3，
        // 不再經 robot.waitHeaderReady() / alpha2services binder。
        // 仍用獨立 background thread（localServices.start() 本身也是 async）。
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    // 等直驅串口就緒（最多 5s，每 100ms poll 一次）
                    for (int i = 0; i < 50; i++) {
                        try {
                            if (HardwareDirectManager.get(MainActivity.this).head().isAvailable()) break;
                        } catch (Exception ignore) {}
                        try { Thread.sleep(100); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
                    }
                    boolean ok = HardwareDirectManager.get(MainActivity.this).head().setNoiseReduction(true);
                    if (!ok) Log.w(TAG, "HeadNoiseDefaultInit: direct send failed (head not ready?)");
                } catch (Exception e) {
                    Log.w(TAG, "Failed to enable default head noise reduction", e);
                }
            }
        }, "HeadNoiseDefaultInit").start();
    }

    private void registerDynamicReceiver() {
        dynamicReceiver = new RobotEventReceiver();
        IntentFilter filter = new IntentFilter();
        // 下面字串全部保留原樣（考古細節見 git history＋RobotEventReceiver 各 case）：
        // key 死 code 留著相容舊韌體；CHEST_ACTION 純輔助 debug，真 sonar 是 SONAR_DISTANCE_ACTION；
        // pirStatus 未經真機驗證；尾段 mic 系 broadcast 語意未定，經 mic_broadcast_debug 收集。
        String[] actions = {
                "com.ubtechinc.key",
                "com.ubtechinc.robot.tts_hint_wakeup",
                "come.ubt.alpha2.gesture",
                "com.ubtechinc.robot_uuid.info",
                RobotWire.ALPHA_QR_CODE,
                RobotWire.ALPHA_WIFI_RESULT,
                RobotWire.ALPHA_BT_CONNECTION,
                "com.ubtechinc.services.Action.ACTION_STOP",
                "com.ubtechinc.services.Action.ROBOT_INTERRUPTED",
                RobotWire.CHEST_ACTION,
                "com.ubtech.securityCamera.pirStatus",
                RobotWire.SONAR_DISTANCE_ACTION,
                "com.ubtechinc.services.ABOUT_TTS",
                "com.ubtechinc.services.ALPHA_SOCKET_ASR_OK",
                "com.ubtechinc.services.SPEECH_ANGLE_5MIC",
                "com.ubtechinc.services.LED_ACTION",
                "com.ubtechinc.services.POWER_SAVE",
                "com.ubtechinc.services.ALPHA_NOTIFY_POWER",
        };
        for (String a : actions) filter.addAction(a);
        registerReceiver(dynamicReceiver, filter);
    }

    /**
     * 安裝預設的未捕捉例外處理器，使程序中任何地方發生的崩潰都會排程重新啟動，
     * 而不是讓機器人的控制面板一直死著，直到有人親自走過去重新啟動應用程式。
     *
     * 做法：發生未捕捉例外時，使用 AlarmManager.setExact()（而不是只排入延遲
     * 的 Handler 工作——正在崩潰／死亡的程序不一定可靠地執行它）在約 1.5 秒後
     * 觸發全新的 MainActivity 啟動，串接到先前的預設處理器（使 ADB／Play 風
     * 格的崩潰日誌仍能看到該例外），然後直接殺掉本程序。透過就地復原來重啟一
     * 個「已經處於損壞狀態」的程序並不可靠；完整重新啟動才是這裡穩健的選擇。
     *
     * （此處的 setExact() 不需要 SCHEDULE_EXACT_ALARM 權限：那只在
     * targetSdkVersion 31 起才需要，而本應用程式的目標是 22。）
     */
    private void installCrashRestartHandler() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        final Context appContext = getApplicationContext();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                Log.e(TAG, "Uncaught exception - scheduling restart", throwable);
                // 啟動即 crash 會變成每 1.5 秒一次重啟循環：60 秒內第 3 次 crash 起唔再自動重啟（見 CrashLoopGuard）。
                boolean allowRestart = true;
                try {
                    android.content.SharedPreferences sp = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                    String csv = CrashLoopGuard.record(sp.getString("crash_times", ""), System.currentTimeMillis());
                    sp.edit().putString("crash_times", csv).commit();
                    allowRestart = CrashLoopGuard.restartAllowed(csv);
                } catch (Throwable ignore) {
                }
                if (!allowRestart) {
                    Log.e(TAG, "Crash loop detected (" + CrashLoopGuard.MAX_CRASHES + " crashes in "
                            + CrashLoopGuard.WINDOW_MS / 1000 + "s) - NOT restarting automatically");
                    return;
                }
                Intent restartIntent = new Intent(appContext, MainActivity.class);
                restartIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                PendingIntent pendingIntent = PendingIntent.getActivity(
                        appContext, 0, restartIntent,
                        // IMMUTABLE：target 22 現在不用，但升上 31+
                        // 沒有這個 flag 即 crash。static final int 會 inline 落 dex，
                        // 舊機 runtime 照行無影響。
                        PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_CANCEL_CURRENT
                                | PendingIntent.FLAG_IMMUTABLE);
                AlarmManager alarmManager = (AlarmManager) appContext.getSystemService(Context.ALARM_SERVICE);
                if (alarmManager != null) {
                    alarmManager.setExact(AlarmManager.ELAPSED_REALTIME,
                            android.os.SystemClock.elapsedRealtime() + 1500, pendingIntent);
                }
            } catch (Exception schedulingFailure) {
                // If even scheduling the restart fails, fall through to the previous
                // handler / process death below rather than losing the crash entirely.
                Log.e(TAG, "Failed to schedule crash restart", schedulingFailure);
            } finally {
                if (previous != null) {
                    previous.uncaughtException(thread, throwable);
                }
                android.os.Process.killProcess(android.os.Process.myPid());
                System.exit(10);
            }
        });
    }

    private AudioCenter audioCenter;

    /**
     * WiFi 狀態 → wifi 指示燈 (三態: wifi 關＝關燈,
     * wifi 開但未連=紅 13, 連上 AP=藍 12)。註冊當下立即檢查一次現狀,
     * 處理「app 開啟之前已經連上/斷線」的情況。
     */

    private void initRobot() {
        // 脫離 Alpha2OpenSdk —— robot 是 RobotStub 純本地 no-op facade
        // (機身無 alpha2services, 舊 binder 調用全部誠實失敗, 見 RobotStub)。
        // chest/head 回幀只走下面的 wireDirectFrameListeners()。
        robot = new RobotStub(this);
        chestQuery = new ChestQuery(this, robot);
        actionDirect = new ActionDirect(this, ubxPlayer);
        actionsPackController = new ActionsPackController(this, actionDirect);
        apkDownloadController = new ApkDownloadController(this);
        ubxApi = new UbxApi(this, ubxPlayer, actionDirect, chestQuery);
        chestUpgrade = new ChestUpgrade(this, chestQuery);
        servoUpgrade = new ServoUpgrade(this, chestQuery);
        batteryUpgrade = new BatteryUpgrade(this, chestQuery);
        // (ringtoneCenter/ledCenter 已在 onCreate 頭段建好，見上面。)
        audioCenter = new AudioCenter(this, ubxPlayer, actionDirect, mainHandler, ledCenter);
        EventBus.get().publish("authorize", "{\"code\":1,\"info\":\"have offline authority\"}");
        Log.i(TAG, "Authorize result: 1 have offline authority");

        // pure-direct: 機身已無 com.ubtechinc.alpha2services，不再做任何 bindService。
        // 胸/頭串口幀由 HardwareDirectManager 經 DirectSerialPort 直接推送，
        // 見 wireDirectFrameListeners()。
        wireDirectFrameListeners();

        // chest_mute_key 事件經 EventBus 照常上 WebSocket。
        ledCenter.registerAlpha2PirAlertListener();
    }

    // -- pure-direct frame wiring -----------------------------------------------
    //
    // 胸/頭 MCU 回幀經 HardwareDirectManager 直收：DirectSerialPort 送出的是完整
    // wire 幀（F8 8F ... ED，官方 05 00 頭或 MCU 事件 00 00 頭），先經 stripSerialFrame()
    // 剝到 payload 層（bytes[0] 即 cmd）再走 latch/EventBus 邏輯。對外發布的
    // chest_rcv/head_rcv 事件用完整幀 hex（信息更多，前端事件 Log 照常顯示）。
    private void wireDirectFrameListeners() {
        try {
            HardwareDirectManager dm = HardwareDirectManager.get(this);
            dm.chest().setFrameListener(new com.ubtechinc.alpha.hardware.DirectSerialPort.OnFrameListener() {
                @Override public void onFrame(byte[] frame) { onDirectChestFrame(frame); }
            });
            dm.head().setFrameListener(new com.ubtechinc.alpha.hardware.DirectSerialPort.OnFrameListener() {
                @Override public void onFrame(byte[] frame) { onDirectHeadFrame(frame); }
            });
            Log.i(TAG, "wireDirectFrameListeners: direct chest/head listeners attached (pure-direct)");
        } catch (Throwable t) {
            Log.w(TAG, "wireDirectFrameListeners failed", t);
        }
    }

    /**
     * 把完整 wire 幀剝到 payload 層（bytes[0] 即 cmd，與舊 AIDL 回調格式一致）。
     * 兼容長式（F8 8F LEN SRC DST CMD PAYLOAD SUM ED；SRC DST = 05 00 官方式
     * 或 00 00 事件式，cmd 在 i+5）和短式（F8 8F LEN CMD PAYLOAD SUM ED，
     * 舊兼容）；找不到幀頭返回 null。
     * 注：cmd 13 讀舵機在壞舵機（如本機 5/6 號）上回短 error 幀
     * （payload [0x0d, 0x01, id]，無角度值），調用方須按 plen/首字節 status
     * 區分 [00 id hi lo] 正常回覆，不可當角度解析。
     */
    static byte[] stripSerialFrame(byte[] frame) {
        if (frame == null) return null;
        int n = frame.length;
        for (int i = 0; i + 5 < n; i++) {
            if ((frame[i] & 0xFF) == 0xF8 && (frame[i + 1] & 0xFF) == 0x8F) {
                int lenByte = frame[i + 2] & 0xFF;
                // 長式：[i+3] 為 05（官方）或 00（事件），[i+4] 為 00，cmd 在 i+5
                if (frame[i + 4] == 0 && (frame[i + 3] == 0x05 || frame[i + 3] == 0)) {
                    int pl = lenByte - 7;
                    if (pl < 0) pl = 0;
                    if (i + 6 + pl > n) pl = Math.max(0, n - (i + 6));
                    byte[] out = new byte[1 + pl];
                    out[0] = frame[i + 5];
                    if (pl > 0) System.arraycopy(frame, i + 6, out, 1, pl);
                    return out;
                }
                // 短式：cmd 在 i+3
                int pl = lenByte - 1;
                if (pl < 0) pl = 0;
                if (i + 4 + pl > n) pl = Math.max(0, n - (i + 4));
                byte[] out = new byte[1 + pl];
                out[0] = frame[i + 3];
                if (pl > 0) System.arraycopy(frame, i + 4, out, 1, pl);
                return out;
            }
        }
        return null;
    }

    private void onDirectHeadFrame(byte[] frame) {
        if (frame == null || frame.length == 0) return;
        EventBus.get().publish("head_rcv", "{\"hex\":\"" + toHex(frame, frame.length) + "\"}");
        // 頭幀不做 latch；收到 cmd 後原廠會做嘅動作（0x81 按鍵／0x83 跌倒／0x96 轉發…）
        // 集中喺 ChestHeadReactions。
        byte[] hp = stripSerialFrame(frame);
        if (hp != null) {
            try {
                reactions().onHeadPayload(hp, hp.length);
            } catch (Throwable t) {
                Log.w(TAG, "head reactions failed", t);
            }
        }
    }

    private volatile ChestHeadReactions reactions;

    private ChestHeadReactions reactions() {
        ChestHeadReactions r = reactions;
        if (r == null) {
            r = new ChestHeadReactions(new ChestHeadReactions.Host() {
                @Override public android.content.Context context() { return MainActivity.this; }
                @Override public ActionDirect actionDirect() { return actionDirect; }
                @Override public TtsCenter tts() { return ttsCenter; }
                @Override public FallRecoveryCenter fall() { return fallRecoveryCenter; }
                @Override public GestureCenter gesture() { return gestureCenter; }
                @Override public void stopAction() { ubxPlayer.stop(); }
            });
            reactions = r;
        }
        return r;
    }

    private void onDirectChestFrame(byte[] frame) {
        if (frame == null || frame.length == 0) return;
        byte[] payload = stripSerialFrame(frame);
        if (payload == null) payload = frame;
        int plen = payload.length;
        // CHEST_SEND_POWER (cmd 0x80) = 胸板每 ~6.2s 主動上報的真電量：
        //   F8 8F 0A 00 00 80 | 01 <percent> <charging> | SUM ED
        // stripSerialFrame() 之後 payload = [0x80, param0, param1, param2]；
        // param1 = 電量 0-100，param2 = 充電 flag。Android BatteryManager 在
        // Alpha2 是 present=false placeholder，見 DeviceStatus.onChestPower()。
        if (plen >= 4 && payload[0] == (byte) 0x80 && deviceStatus != null) {
            try {
                deviceStatus.onChestPower(payload[2] & 0xFF, payload[3] != 0);
            } catch (Throwable t) {
                Log.w(TAG, "onChestPower failed", t);
            }
        } else if (plen == 3 && payload[0] == (byte) 0x80 && deviceStatus != null
                && HardwareVersion.is2Mic()) {
            // 2-mic：[0x80, 低電旗標, 電量]（5-mic 先有第 3 個 param＝充電 flag），見 onChestPower2Mic。
            try {
                deviceStatus.onChestPower2Mic(payload[2] & 0xFF);
            } catch (Throwable t) {
                Log.w(TAG, "onChestPower2Mic failed", t);
            }
        }
        // CHES_SEND_TEMPBEYOND (cmd 0x8D) = 胸板 ~5s 一幀過熱警示：
        //   F8 8F 08 00 00 8D | <level> | SUM ED（實測 level=2）
        // 只在熱的時候出；DeviceStatus 收到後 30 秒無新 frame 會自動回落正常。
        if (plen >= 2 && payload[0] == (byte) 0x8D && deviceStatus != null) {
            try {
                deviceStatus.onChestTempBeyond(payload[1] & 0xFF);
            } catch (Throwable t) {
                Log.w(TAG, "onChestTempBeyond failed", t);
            }
        }
        // 0x35 查詢回覆 → 省電離開時要唔要先重發充電播放（原廠 mOpenChargePlay）。
        PowerControl.onChestFrame(payload, plen);
        // 收到 cmd 後原廠會做嘅動作（0x8A／0x8C／0x8D／0x92／0x89／0x96），見 ChestHeadReactions。
        try {
            reactions().onChestPayload(payload, plen);
        } catch (Throwable t) {
            Log.w(TAG, "chest reactions failed", t);
        }
        // CHES_SEND_SHUTDWON (cmd 0x83) = 胸板通知 Android「我要斷電」。原廠
        // AlphaMainSeviceImpl 收到後行 processPowerOff(true)：停動作／播關機 TTS、
        // 2 秒後送胸板 0x02＋頭板 0x16。本 App 已移除關機 TTS，停播後即刻送 frame。
        if (plen >= 1 && payload[0] == RobotWire.CHES_SEND_SHUTDOWN) {
            try {
                onChestShutdownNotify();
            } catch (Throwable t) {
                Log.w(TAG, "onChestShutdownNotify failed", t);
            }
        }
        // 全部 chest_rcv 照 publish；前端 Event Log 有「胸板原始回報」toggle：
        // 開 = 連 0x80/0x8B/0x8D 都顯示，關 = 全部 chest_rcv 不顯示（其他 event 照舊）。
        // logcat 的 DirectSerialPort RX hex 照樣保留（0x8B/0x8D 有 counter 靜音）。
        EventBus.get().publish("chest_rcv", "{\"hex\":\"" + toHex(frame, frame.length) + "\"}");
        handleChestObstacleFrame(payload, plen);
        // pure-direct: 心口 mute 鍵 (-111/0x91) 與 PIR (-109/0x93) 直接從串口幀來。
        // 舊路徑（CHEST_ACTION broadcast 由 alpha2services 轉發）已隨 APK 移除而消失，
        // 這裡按舊 RobotEventReceiver 同一套語義直推：sub-value 1=按下/進入，0=放開/離開。
        if (plen >= 1) {
            if (payload[0] == (byte) -111) {
                boolean pressed = plen < 2 || payload[1] == 1;
                EventBus.get().publish("chest_mute_key", "{\"pressed\":" + pressed + "}");
                try { onMuteKeyEvent(pressed); } catch (Throwable t) { Log.w(TAG, "onMuteKeyEvent failed", t); }
            } else if (payload[0] == (byte) -109) {
                boolean pirTriggered = plen < 2 || payload[1] == 1;
                EventBus.get().publish("alpha2_pir_state", "{\"triggered\":" + pirTriggered + "}");
                try { onPirStateReceived(pirTriggered); } catch (Throwable t) { Log.w(TAG, "onPirStateReceived failed", t); }
            }
        }
        // 優先處理升級 ACK (48/49/50)，交給 ChestUpgrade 認領
        // （傳埋原始幀取回聲 index；這行以外解析區一字不動）。
        if (chestUpgrade.onAckFrame(frame, payload, plen)) return;
        // 電池升級 ACK (0x45/0x46/0x47) 交給 BatteryUpgrade 認領（同樣 ID=1 長式＋滾動 index）。
        if (batteryUpgrade != null && batteryUpgrade.onAckFrame(frame, payload, plen)) return;
        // 舵機升級 16/17 ACK＋134 結果交給 ServoUpgrade 認領（ChestQuery 版本 fallback 之前）。
        if (servoUpgrade != null && servoUpgrade.onFrame(frame, payload, plen)) return;
        // 版本/UUID 回覆 latch 交給 ChestQuery 認領 (升級 ACK 上面已優先處理)。
        if (chestQuery.onFrame(frame, payload, plen)) return;
    }

    /**
     * 胸板 0x83（CHES_SEND_SHUTDWON）＝胸板通知 Android 佢要斷電。
     * 停目前 TTS／動作／小智播放 → 胸板 cmd 0x02＋頭板 cmd 0x16 →
     * 再等 500ms → 嘗試 Android shutdown。關機告別 TTS 已移除，所以唔使等 2 秒。
     * 重複的 0x83 由上層 {@link PowerControl#beginShutdown(Context)} 擋掉。
     */
    private void onChestShutdownNotify() {
        if (!PowerControl.beginShutdown(this)) {
            Log.i(TAG, "chest 0x83 shutdown notify ignored (already shutting down)");
            return;
        }
        Log.i(TAG, "chest 0x83 shutdown notify: graceful shutdown start");
        EventBus.get().publish("chest_shutdown", "{}");
        prepareForShutdown();
        PowerControl.sendShutdownFramesAfter(this, 0L);
    }

    /** 省電模式用：只送固定站姿，唔經 action 播放（唔會自動離開省電）。
     *  0x40 [1,1] 蹲低之後，離開省電時用呢個叫機械人企返起身。 */
    static boolean standUpForPowerSave() {
        MainActivity m = sInstance;
        if (m == null || m.actionDirect == null) return false;
        try {
            return m.actionDirect.standUp();
        } catch (Throwable t) {
            Log.w(TAG, "power save stand-up failed", t);
            return false;
        }
    }

    /** PowerControl 關機前共用（HTTP 面板／0x83）：停動作、小智播放、TTS。
     *  關機告別 TTS 已移除，呢度只停播、唔會再講嘢。 */
    static void prepareForShutdown() {
        MainActivity m = sInstance;
        if (m != null) m.prepareForShutdownInternal();
    }

    private void prepareForShutdownInternal() {
        // 坐低到斷電之間唔准再郁舵機（任何入口嘅「停止」會播蹲下站起）。
        // 關機 frame 0x02 唔經呢個鎖。
        com.ubtechinc.alpha.hardware.MotionLock.lock("");
        try {
            ubxPlayer.stop();
        } catch (Throwable t) {
            Log.w(TAG, "shutdown: stop action failed", t);
        }
        try {
            if (xiaozhiBridge != null) xiaozhiBridge.stopSpeechPlayback();
        } catch (Throwable t) {
            Log.w(TAG, "shutdown: stop xiaozhi playback failed", t);
        }
        try {
            if (ttsCenter != null) {
                ttsCenter.stop();
            }
        } catch (Throwable t) {
            Log.w(TAG, "shutdown: stop TTS failed", t);
        }
    }

    // -- pure-direct 共用回包 helper (directCode／codeResponse／codeResponseReady／
    // jsonSafe／toHex／readFully 留在這裡，各 center 經 MainActivity. 直用) --
    static UbxErrorCode.API_ERROR_CODE directCode(boolean ok) {
        return ok ? UbxErrorCode.API_ERROR_CODE.API_ERROR_SUCCEED
                : UbxErrorCode.API_ERROR_CODE.API_ERROR_FAILED;
    }

    // -- 本地語意配對: 完全取代悠聊 APK (com.ubtech.iflytekmix) -------------------
    //
    // 悠聊 APK 反編譯還原出來的完整 pipeline (見對話 history) 是:
    //   機身 ASR 辨識完一句話 -> JsonResultParse 解析成 operation+slots
    //     -> RobotActionBusiness.startBusiness(): TTS(200ms sleep)Action
    // OpenAlpha2 已經有自己的 robot.speech_startTTS()/robot.action_PlayActionName(),
    // 不需要悠聊那層 RobotHandle wrapper, 只需要搬「文字 -> operation/答案/動作」
    // 這層語意配對 (SemanticMatcherZh, 由悠聊 assets/local_semantic 那 850 條
    // 問法還原) 以及這個時序。
    //
    // 掛在哪裡: 前端統一經由 speech/semantic_simulate 觸發, 讓所有輸入方法 (真人說話/打字模擬) 都走
    // 同一條路, 避免重複 TTS。中英文由 SemanticCenter 根據對話語言／輸入文字決定, 只看輸入文字內容,
    // 不理會 ASR engine 目前設定的是哪種語言。

    // static 縫留在這裡 (frozen onDirectChestFrame／RobotEventReceiver 經這裡進入，簽名不變)。
    /** RobotEventReceiver／onDirectChestFrame 收到胸口 mute 鍵 (-111) 時直接呼叫
     *  (簽名不變)：轉交 XiaozhiBridge；sInstance／xiaozhiBridge 任一 null 即 no-op。 */
    public static void onMuteKeyEvent(final boolean pressed) {
        final MainActivity m = sInstance;
        if (m == null || m.xiaozhiBridge == null) {
            return;
        }
        m.xiaozhiBridge.onMuteKeyEvent(pressed);
    }

    /** 接住 TtsCenter.checkTtsDataSyncLegacy() 發出的 ACTION_CHECK_TTS_DATA 結果。只
     *  處理這個 app 自己認得的 requestCode, 其他一律交回給 super (雖然目前這個
     *  app 沒有其他地方用 startActivityForResult(), 但這是基本禮貌, 不應該
     *  吞掉所有 requestCode)。 */
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == TtsCenter.TTS_DATA_CHECK_REQUEST_CODE) {
            ttsCenter.onTtsDataResult(data);
        }
    }

    // -- A 端：機器人直連 BT／USB 手柄／鍵盤 ----------------------------------
    // HID 經這三個回調進（見 GamepadCenter 兩端分別註解）。
    // - 分邊執行：鍵盤類來源（KEYBOARD 有、GAMEPAD／JOYSTICK 無）行 kb 映射，
    //   其餘行 pad 映射；認得的鍵即攔即執行（按鍵就動，兩邊預設開）。
    // - 該邊開關（HTML「直連手柄／直連鍵盤」，gamepad/input/*）關了就只記不做。
    // - 認不到的鍵：記 unmapped（帶 code）再放行／吞（鍵盤吞、滑鼠吞、手柄放行）。
    // - 滑鼠類（MOUSE 來源，一體觸控板）：一律吞，不入系統。
    // 重複 down（長按 repeat，getRepeatCount>0）一律靜默吞，不記不播。
    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        try {
            if (gamepadCenter != null && event != null
                    && event.getAction() != android.view.KeyEvent.ACTION_MULTIPLE) {
                int kc = event.getKeyCode();
                int src = 0;
                try {
                    src = event.getSource();
                } catch (Throwable ignored) {
                }
                boolean isGame = (src & android.view.InputDevice.SOURCE_GAMEPAD)
                        == android.view.InputDevice.SOURCE_GAMEPAD
                        || (src & android.view.InputDevice.SOURCE_JOYSTICK)
                        == android.view.InputDevice.SOURCE_JOYSTICK;
                boolean isKb = (src & android.view.InputDevice.SOURCE_KEYBOARD)
                        == android.view.InputDevice.SOURCE_KEYBOARD;
                boolean isMouse = (src & android.view.InputDevice.SOURCE_MOUSE)
                        == android.view.InputDevice.SOURCE_MOUSE;
                boolean pressed = event.getAction() == android.view.KeyEvent.ACTION_DOWN;
                // 鍵盤類（無手柄位）行 kb 邊，其餘一律 pad 邊（含 DPAD-only 帽）。
                String side = (isKb && !isGame) ? GamepadCenter.SIDE_KB : GamepadCenter.SIDE_PAD;
                boolean enabled = gamepadCenter.isInputEnabled(side);
                // 滑鼠類：成個功能關了——靜默吞，不記事件不入系統。
                if (isMouse) {
                    return true;
                }
                String logical = GamepadCenter.keyCodeToLogical(kc);
                if (logical != null && GamepadCenter.isKnownKey(side, logical)) {
                    if (event.getRepeatCount() > 0) return true;
                    if (enabled) {
                        gamepadCenter.handleRobotKey(kc, pressed, src, side);
                    } else {
                        gamepadCenter.recordOnlyRobotKey(kc, pressed, side);
                    }
                    return true;
                }
                // 未映射：外接鍵盤吞（不入系統）、手柄放行；一律先記。
                if (isKb && !isGame) {
                    if (event.getRepeatCount() == 0) gamepadCenter.handleRobotUnknown(kc, pressed, src);
                    return true;
                }
                if (isGame) {
                    gamepadCenter.handleRobotUnknown(kc, pressed, src);
                }
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "gamepad dispatchKeyEvent failed", t);
        }
        return super.dispatchKeyEvent(event);
    }

    // 外接輸入黑洞（滑鼠／觸控板整個功能關了）：
    // - TOOL_TYPE_MOUSE：一律吞（左中右按鈕＋位移）。
    // - 觸控屏類觸摸：只吞外接設備（isExternal；部份藍牙觸控板行絕對模式，
    //   扮觸控屏，不在這裡攔會按到機身 view）。機身自帶觸控屏（如果有）放行——
    //   本機經 dumpsys input 核實過無觸控屏硬件，所以現階段外來即吞得。
    // 手指／觸控筆經機身屏照行，機身按鈕照按得。
    /**
     * 外接設備判別（isExternal 要 API 26，本 project compileSdk 25 無此符號，
     * 故 reflection＋名字後備；行不到即當機身設備＝放行，不會誤吞）。
     */
    private static boolean isExternalInputDevice(int deviceId) {
        android.view.InputDevice dev = null;
        try {
            dev = android.view.InputDevice.getDevice(deviceId);
        } catch (Throwable t) {
            return false;
        }
        if (dev == null) return false;
        try {
            java.lang.reflect.Method m = dev.getClass().getMethod("isExternal");
            Object r = m.invoke(dev);
            if (r instanceof Boolean) return ((Boolean) r).booleanValue();
        } catch (Throwable ignored) {
        }
        try {
            String nm = dev.getName() != null ? dev.getName() : "";
            if (nm.contains("rk29") || nm.startsWith("C-Media")
                    || nm.equals("Virtual") || nm.isEmpty()) return false;
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 觸控板判別（名含 touchpad／trackpad 即是；ThinkPad 之類不含完整字串，
     * 誤中不到；null／未知名一律當真滑鼠＝吞）。
     */
    private static boolean isTouchpadDevice(int deviceId) {
        try {
            android.view.InputDevice dev = android.view.InputDevice.getDevice(deviceId);
            if (dev == null || dev.getName() == null) return false;
            String nl = dev.getName().toLowerCase(java.util.Locale.US);
            return nl.contains("touchpad") || nl.contains("trackpad");
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 觸控板／滑鼠分流（touch＋motion 共用；回 true＝吞了）。
     * - 觸控板（名判）：kb 邊開即經 handleRobotTouchpad 節流轉頭 19/20；
     *   關了靜默吞。相對＋絕對模式都行（delta 累積）。
     * - 真滑鼠：一律吞（按鈕／位移／觸控，連 Event Log 都不出）。
     * - 外接觸控屏（不是觸控板名）：保守吞；機身屏放行。
     * - 手柄／搖桿／其他：一律 false，交回正常鏈。
     */
    private boolean routeTouchpadMotion(android.view.MotionEvent event) {
        if (gamepadCenter == null || event == null) return false;
        int src = 0;
        try {
            src = event.getSource();
        } catch (Throwable ignored) {
        }
        boolean mouseBit = (src & android.view.InputDevice.SOURCE_MOUSE)
                == android.view.InputDevice.SOURCE_MOUSE;
        boolean touchBit = (src & android.view.InputDevice.SOURCE_TOUCHSCREEN)
                == android.view.InputDevice.SOURCE_TOUCHSCREEN;
        if (!mouseBit && !touchBit) return false;
        int deviceId = 0;
        try {
            deviceId = event.getDeviceId();
        } catch (Throwable ignored) {
        }
        if (isTouchpadDevice(deviceId)) {
            if (!gamepadCenter.isInputEnabled(GamepadCenter.SIDE_KB)) return true;
            int ai = 0;
            try {
                ai = event.getActionIndex();
                if (ai < 0 || ai >= event.getPointerCount()) ai = 0;
            } catch (Throwable ignored) {
            }
            float x = 0f;
            float y = 0f;
            try {
                x = event.getAxisValue(android.view.MotionEvent.AXIS_X, ai);
                y = event.getAxisValue(android.view.MotionEvent.AXIS_Y, ai);
            } catch (Throwable t) {
                return true;
            }
            int masked = android.view.MotionEvent.ACTION_MASK;
            try {
                masked = event.getActionMasked();
            } catch (Throwable ignored) {
            }
            boolean down = masked == android.view.MotionEvent.ACTION_DOWN
                    || masked == android.view.MotionEvent.ACTION_POINTER_DOWN
                    || masked == android.view.MotionEvent.ACTION_HOVER_ENTER
                    || masked == android.view.MotionEvent.ACTION_UP
                    || masked == android.view.MotionEvent.ACTION_POINTER_UP
                    || masked == android.view.MotionEvent.ACTION_HOVER_EXIT
                    || masked == android.view.MotionEvent.ACTION_CANCEL;
            try {
                gamepadCenter.handleRobotTouchpad(deviceId, x, y, down);
            } catch (Throwable t) {
                android.util.Log.w(TAG, "handleRobotTouchpad failed", t);
            }
            return true;
        }
        int tool = -1;
        try {
            int ai = event.getActionIndex();
            if (ai < 0 || ai >= event.getPointerCount()) ai = 0;
            tool = event.getToolType(ai);
        } catch (Throwable ignored) {
        }
        if (tool == android.view.MotionEvent.TOOL_TYPE_MOUSE) return true;
        if (touchBit) {
            try {
                return isExternalInputDevice(deviceId);
            } catch (Throwable t) {
                return true;
            }
        }
        return mouseBit;
    }

    // 觸控板轉頭＋滑鼠掐死點：dispatchTouchEvent（最前，view 吃之前）。
    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent event) {
        try {
            if (routeTouchpadMotion(event)) return true;
        } catch (Throwable t) {
            android.util.Log.w(TAG, "gamepad dispatchTouchEvent failed", t);
        }
        return super.dispatchTouchEvent(event);
    }

    // 滑鼠類位移掐死點：dispatchGenericMotionEvent（最前，view 吃之前）。
    // 背景：onGenericMotionEvent 太遲——hover／滾輪／觸控板點擊會先給 view 吞了
    // （如機身 Copy 按鈕給滑鼠按到），activity override 攔不到。觸控屏
    // （TOUCHSCREEN，0x1002，與 MOUSE 0x2002 位不重疊）不受影響，機身 Copy 按鈕
    // 手指照按得。手柄搖桿（JOYSTICK／GAMEPAD 位）放行，交下面處理。
    @Override
    public boolean dispatchGenericMotionEvent(android.view.MotionEvent event) {
        try {
            // 觸控板轉頭／滑鼠吞（見上；手柄搖桿源不經這裡，落下面）。
            if (routeTouchpadMotion(event)) return true;
        } catch (Throwable t) {
            android.util.Log.w(TAG, "gamepad dispatchGenericMotionEvent failed", t);
        }
        return super.dispatchGenericMotionEvent(event);
    }

    @Override
    // 滑鼠已在上面 dispatchGenericMotionEvent 掐死，這裡只剩手柄搖桿。
    public boolean onGenericMotionEvent(android.view.MotionEvent event) {
        try {
            if (gamepadCenter != null && event != null
                    && ((event.getSource() & android.view.InputDevice.SOURCE_JOYSTICK)
                    == android.view.InputDevice.SOURCE_JOYSTICK
                    || (event.getSource() & android.view.InputDevice.SOURCE_GAMEPAD)
                    == android.view.InputDevice.SOURCE_GAMEPAD)) {
                float lx = 0f;
                float ly = 0f;
                float rx = 0f;
                float ry = 0f;
                try {
                    lx = event.getAxisValue(android.view.MotionEvent.AXIS_X);
                    ly = event.getAxisValue(android.view.MotionEvent.AXIS_Y);
                    rx = event.getAxisValue(android.view.MotionEvent.AXIS_Z);
                    ry = event.getAxisValue(android.view.MotionEvent.AXIS_RZ);
                } catch (Throwable ignored) {
                }
                // 零位事件一定要照推：搖桿彈回中去到 0 是「放手」訊號；舊 code
                // 在 lx/ly/rx/ry 全 0 時直接跳過，handleStickDir 永遠見不到回中，
                // 方向 hold 留住，再推反方向就會前後抵消／行幾步就停。
                // applyAxis 自己每 150ms 節流發佈，不會洗版。
                // pad 邊關了：靜默吞（不記）。
                if (gamepadCenter.isInputEnabled(GamepadCenter.SIDE_PAD)) {
                    gamepadCenter.handleRobotAxis(lx, ly, rx, ry, "robot");
                }
                return true;
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "gamepad onGenericMotionEvent failed", t);
        }
        return super.onGenericMotionEvent(event);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (sInstance == this) {
            sInstance = null;
        }
        // 逐個 null-guard（onCreate 中途炸/早退再 destroy）。
        mainHandler.removeCallbacks(bootVoiceRunnable);
        unregisterPanelAuthPrefListener();
        if (gestureCenter != null) gestureCenter.shutdown();
        if (gamepadCenter != null) gamepadCenter.shutdown();
        if (ubxPlayer != null) ubxPlayer.stopVoice();
        if (micCenter != null) micCenter.shutdownMicHold();
        if (fallRecoveryCenter != null) fallRecoveryCenter.shutdown();
        if (deviceStatus != null) deviceStatus.setAccelerometerEnabled(false);
        if (ttsCenter != null) ttsCenter.shutdown();
        if (localServices != null) {
            try { localServices.stop(); } catch (Throwable ignored) {}
        }
        if (xiaozhiBridge != null) xiaozhiBridge.shutdown();
        if (httpServer != null) {
            httpServer.stop();
        }
        if (robot != null) {
            robot.releaseApi();
        }
        if (vosk != null) {
            try {
                vosk.shutdown();
            } catch (Throwable ignore) {
            }
        }
        if (localLlm != null) {
            try {
                localLlm.shutdown();
            } catch (Throwable ignore) {
            }
        }
        if (actionsPackController != null) {
            try {
                actionsPackController.shutdown();
            } catch (Throwable ignore) {
            }
        }
        if (apkDownloadController != null) {
            try {
                apkDownloadController.shutdown();
            } catch (Throwable ignore) {
            }
        }
        if (dynamicReceiver != null) {
            try {
                unregisterReceiver(dynamicReceiver);
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (deviceStatus != null) deviceStatus.unregisterBatteryReceiver();
        if (ledCenter != null) ledCenter.unregisterWifiLedReceiver();
        if (panelUrlReceiver != null) {
            try {
                unregisterReceiver(panelUrlReceiver);
                panelUrlReceiver = null;
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (faceTrackCenter != null) {
            try { faceTrackCenter.shutdown(); } catch (Throwable ignored) {}
        }
        if (colorTrackCenter != null) {
            try { colorTrackCenter.shutdown(); } catch (Throwable ignored) {}
        }
        if (objectTrackCenter != null) {
            try { objectTrackCenter.shutdown(); } catch (Throwable ignored) {}
        }
        if (videoCenter != null) {
            try { videoCenter.stopIfRecording(); } catch (Throwable ignored) {}
        }
        if (cameraController != null) cameraController.shutdown();
        if (audioController != null) audioController.shutdown();
        if (audioPlaybackController != null) audioPlaybackController.shutdown();
        if (ledCenter != null) ledCenter.shutdown();
        if (ringtoneCenter != null) ringtoneCenter.stopRingtonePlayback();
        if (musicController != null) musicController.shutdown(); // 音樂 tab 的 MediaPlayer：之前沒有人 release，Activity 銷毀即洩漏
        // 之前這裡沒有呼叫 stopLocalMusicPlayback()/stopRadioPlayback() -
        // onDestroy() 就算執行了也不會釋放正在播放的 currentMusicPlayer/currentRadioPlayer,
        // 一直以來都是個 leak (MediaPlayer native resource 沒有 release())。沿用
        // stopRingtonePlayback() 一樣的做法, 在這裡一併全部停止。
        if (audioCenter != null) {
            audioCenter.stopLocalMusicPlayback();
            audioCenter.stopRadioPlayback();
            audioCenter.shutdown();
        }
        if (apiDispatcher != null) apiDispatcher.shutdown(); // YouTube audio proxy loopback server
    }

    @Override
    protected void onResume() {
        super.onResume();
        // onCreate 見到關機標記會直接 finish()；防生命週期仍然行到呢度時 NPE。
        if (deviceStatus == null) return;
        // web panel 改／清 token 會寫同一個 SharedPreferences：註冊監聽即時刷新。
        registerPanelAuthPrefListener();
        // Wi-Fi IP 可能喺 pause 期間轉咗而 receiver 冇補到，入返畫面再對一次。
        updatePanelUrlDisplay();
        updatePanelAuthDisplay();
    }

    @Override
    protected void onPause() {
        unregisterPanelAuthPrefListener();
        super.onPause();
    }

    /** 機身畫面顯示面板 token（大字）；停用時顯示紅色 OFF 警告。必須喺 UI thread 呼叫。 */
    private void updatePanelAuthDisplay() {
        if (panelAuthView == null) return;
        final String token = PanelAuth.currentTokenOrEmpty(this);
        final boolean enabled = !token.isEmpty();

        if (enabled) {
            panelAuthView.setText(token);
            panelAuthView.setTextSize(TypedValue.COMPLEX_UNIT_SP, UI_VALUE_TEXT_SP);
            panelAuthView.setTextColor(UI_ACCENT);
            panelAuthView.setBackground(makeRoundedRect(UI_TOKEN_BG, UI_BORDER, 10));
        } else {
            panelAuthView.setText("OFF");
            panelAuthView.setTextSize(TypedValue.COMPLEX_UNIT_SP, UI_VALUE_TEXT_SP);
            panelAuthView.setTextColor(UI_ERR);
            panelAuthView.setBackground(makeRoundedRect(UI_ERR_BG, UI_ERR_BORDER, 10));
        }
        panelAuthView.setClickable(enabled);

        if (panelAuthHintView != null) {
            panelAuthHintView.setVisibility(enabled ? View.GONE : View.VISIBLE);
            if (!enabled) {
                panelAuthHintView.setText("面板認證已停用 · Auth disabled\n"
                        + "同網段任何人都可以控制機械人\n"
                        + "Anyone on this network can control the robot");
            }
        }
        if (panelAuthCopyBtn != null) {
            panelAuthCopyBtn.setEnabled(enabled);
            panelAuthCopyBtn.setAlpha(enabled ? 1f : 0.4f);
        }
    }

    /** 監聽 panel token：web panel 嘅 set／clear 同進程寫 SharedPreferences，會即時通知。 */
    private void registerPanelAuthPrefListener() {
        if (panelAuthPrefListener != null) return;
        panelAuthPrefListener = new SharedPreferences.OnSharedPreferenceChangeListener() {
            @Override
            public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
                if (!PanelAuth.PREF_PANEL_TOKEN.equals(key)) return;
                // SharedPreferences 通知可能喺 HTTP server thread；UI 更新要返主 thread。
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!isFinishing() && !isDestroyed()) updatePanelAuthDisplay();
                    }
                });
            }
        };
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(panelAuthPrefListener);
    }

    private void unregisterPanelAuthPrefListener() {
        if (panelAuthPrefListener == null) return;
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(panelAuthPrefListener);
        panelAuthPrefListener = null;
    }

    // -- 機身狀態頁 UI helper（與 web panel 卡片式配色一致） ----------------------

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable makeRoundedRect(int fillColor, int strokeColor, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fillColor);
        d.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) d.setStroke(dp(1), strokeColor);
        return d;
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(makeRoundedRect(UI_CARD, UI_BORDER, 12));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);
        return card;
    }

    private TextView makeCardLabel(String text) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        label.setTextColor(UI_MUTED);
        label.setAllCaps(false);
        label.setPadding(0, 0, 0, dp(6));
        return label;
    }

    /** 卡片底部動作列：兩張卡嘅 Copy 掣都用同一個位、同一個樣式。 */
    private LinearLayout makeCardActionRow(View action) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.END);
        row.setPadding(0, dp(10), 0, 0);
        row.addView(action);
        return row;
    }

    private Button makePrimaryButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTextColor(Color.WHITE);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(primaryButtonBackground());
        b.setMinWidth(0);
        b.setMinHeight(0);
        b.setMinimumWidth(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        if (Build.VERSION.SDK_INT >= 21) {
            // 用自訂 flat background，不要 framework Button 的 tint／升降陰影，
            // 否則與旁邊的卡片不一致。
            b.setBackgroundTintList(null);
            b.setStateListAnimator(null);
            b.setElevation(0f);
        }
        return b;
    }

    private Drawable primaryButtonBackground() {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed},
                makeRoundedRect(UI_ACCENT_DOWN, 0, 8));
        states.addState(new int[]{}, makeRoundedRect(UI_ACCENT, 0, 8));
        return states;
    }

    private void updatePanelUrlDisplay() {
        final String newIp = deviceStatus.getWifiIp();
        final String newUrl = "http://" + newIp + ":" + HttpServer.PORT + "/";
        currentPanelUrl = newUrl;
        if (panelLinkView != null) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    panelLinkView.setText(newUrl);
                }
            });
        }
        Log.i(TAG, "Panel URL updated to " + newUrl + " (ip=" + newIp + ")");
    }

    private void registerPanelUrlReceiver() {
        panelUrlReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                String action = intent != null ? intent.getAction() : "";
                if (WifiManager.NETWORK_STATE_CHANGED_ACTION.equals(action)
                        || WifiManager.WIFI_STATE_CHANGED_ACTION.equals(action)
                        || android.net.ConnectivityManager.CONNECTIVITY_ACTION.equals(action)
                        || "android.net.wifi.WIFI_AP_STATE_CHANGED".equals(action)) {
                    // 延時 500ms 等 DHCP 完成取到新 IP
                    mainHandler.postDelayed(new Runnable() {
                        @Override public void run() { updatePanelUrlDisplay(); }
                    }, 700);
                }
                if (android.net.ConnectivityManager.CONNECTIVITY_ACTION.equals(action)
                        && xiaozhiBridge != null) {
                    boolean online = false;
                    try {
                        android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                                getSystemService(Context.CONNECTIVITY_SERVICE);
                        android.net.NetworkInfo ni = cm != null ? cm.getActiveNetworkInfo() : null;
                        online = ni != null && ni.isConnected();
                    } catch (Throwable ignored) {
                    }
                    if (online) {
                        xiaozhiBridge.maybeAutoConnect("connectivity");
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        filter.addAction(android.net.ConnectivityManager.CONNECTIVITY_ACTION);
        filter.addAction("android.net.wifi.WIFI_AP_STATE_CHANGED");
        registerReceiver(panelUrlReceiver, filter);
    }

    // -- API 分派 ----------------------------------------------------------------

    // ---------------- 小智 (XiaoZhi) AI 對話 ----------------
    //
    // 「/api/xiaozhi/...」命名空間——AI對話不屬於機器人自己的 AIDL
    // 介面。整體協定／第一階段範圍見 XiaozhiClient 的類別 javadoc
    // explanation.

    /** Radio Browser (radio-browser.info) 的其中一個 API 主機 - 官方文件建議客戶端
     *  對 "all.api.radio-browser.info" 做 DNS 解析再從多個鏡像之間挑選, 但這台機器沒有
     *  DNS SRV/多鏡像 failover 的需求 (一台家用機器人, 不是高流量服務), 直接用
     *  官方文件範例裡出現的 de1 這個固定主機就已經足夠, 保持程式碼簡單。 */
    /** 將 InputStream 完整讀入 UTF-8 字串（共用實現見 {@link IOUtil}）。 */
    static String readFully(java.io.InputStream in) throws java.io.IOException {
        return IOUtil.readFully(in);
    }

    // -- handleApi 缺口 (mic core 未搬)：dispatcher 經 Host 調回來，
    // core 搬完跟著走。 --

    // -- GestureCenter.Host (0x5e 總停鍵)：轉交 SpeechCenter (TTS orchestration)。 --
    @Override public void stopAllSpeech() { if (speechCenter != null) speechCenter.stopAllSpeech(); }

    /** 處理 POST /upload/audio：來自瀏覽器麥克風的原始 PCM 位元組（16kHz 單聲
     * 道 16 位元，與 AudioPlaybackController 的格式一致——見
     * AudioPlaybackController.SAMPLE_RATE_HZ 與 app-mic.js 的
     * TALK_TARGET_SAMPLE_RATE），排入佇列以供播放。播放必須已在運行
     * （audio/play/start）——這裡不會隱含地啟動它，因此使用者停止說話後若又有
     * 零星的上傳，也不會自行重新開啟喇叭工作階段。 */
    private HttpServer.ApiResponse handleUpload(String path, Map<String, String> query, byte[] body,
            Map<String, String> headers) {
        // 整個面板上鎖：啟用中全部上載（chest／music／audio）都要 token
        //（Bearer header 主，panel_token query 為 fallback；見 PanelAuth，未啟用即放行）。
        HttpServer.ApiResponse gate = PanelAuth.requireAuth(this, query, headers);
        if (gate != null) return gate;
        if ("audio".equals(path)) {
            audioPlaybackController.enqueuePcm(body);
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"bytes\":" + body.length + "}");
        }
        if ("music".equals(path)) {
            return audioCenter.handleMusicUpload(query, body);
        }
        // 胸固件上載閘口在上面 handleUpload 入口統一做（整個面板上鎖）；
        // 保留 "chest".equals(path) 字面比對，不經 helper——check-openapi-drift.py
        // 靠這個字面抽 upload 路由，一改即誤報 missing）。
        if ("chest".equals(path)) {
            return chestUpgrade.handleChestUpload(query, body);
        }
        if ("battery".equals(path)) {
            return batteryUpgrade.handleBatteryUpload(query, body);
        }
        if ("servo-fw".equals(path)) {
            return servoUpgrade.handleServoFwUpload(query, body);
        }
        if ("policy".equals(path)) {
            return policyCenter.handleUpload(query, body);
        }
        return HttpServer.ApiResponse.error("Unknown upload path: " + path);
    }

    private void handleStream(String path, Map<String, String> query, java.net.Socket socket,
            Map<String, String> headers) throws java.io.IOException {
        // 鎖機時串流都要驗（之前全開會漏相機／麥克風；<img>／fetch 帶 query fallback，見 PanelAuth）。
        HttpServer.ApiResponse gate = PanelAuth.requireAuth(this, query, headers);
        if (gate != null) {
            HttpServer.writeResponse(socket.getOutputStream(), gate, false);
            return;
        }
        if ("camera".equals(path)) {
            cameraApi.handleCameraStream(socket);
        } else if ("album".equals(path)) {
            cameraApi.handleAlbumStream(socket, query, headers);
        } else if ("album_zip".equals(path)) {
            cameraApi.handleAlbumZip(socket, query);
        } else if ("mic".equals(path)) {
            micCenter.handleMicStream(socket);
        } else {
            byte[] msg = ("Not found: /stream/" + path).getBytes(StandardCharsets.UTF_8);
            java.io.OutputStream out = socket.getOutputStream();
            // 補 Content-Type＋CORS，與其他回應看齊。
            out.write(("HTTP/1.1 404 Not Found\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: " + msg.length
                    + "\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(msg);
            out.flush();
        }
    }

    // 這裡留薄 shim 不直接改 call site，因為 onDirectChestFrame 區間凍結（有人同時改動 serial frame 解析，那區一字不動）。
    private void handleChestObstacleFrame(byte[] bytes, int len) {
        if (sonarCenter != null) sonarCenter.handleChestObstacleFrame(bytes, len);
    }

    // action/list 一律行 ActionDirect.actionListDirect() (讀 actionInfo.txt + UbxPlayer)。
    // 以下僅剩 ubx/servo 共用實現。
    // -- Ubx 直播共用實現（/api/direct/ubx/* 與 /api/alpha2/ubx/* 與調；
    // 搶佔式：播新動作自動停舊動作，與原廠 playActionName 打斷語義一致）--
    // 動作配樂已并入 UbxPlayer 內 voice 線（a/j/a/o 官方語義），此處不再另起 MediaPlayer。
    // 配樂寻址规則见 UbxPlayer.resolveVoiceFile：ubx去擴展名/music名，缺省退回目錄首首 mp3。
    // (Map.getOrDefault 在 API 22 會 NoSuchMethodError, 一律經 ApiValidator.optional()
    // 取代; 空字串與缺席一樣回 default, 非法值拋 IllegalArgumentException → 400)。
    static boolean isOk(UbxErrorCode.API_ERROR_CODE code) {
        return code == UbxErrorCode.API_ERROR_CODE.API_ERROR_SUCCEED;
    }

    static HttpServer.ApiResponse codeResponse(UbxErrorCode.API_ERROR_CODE code) {
        return HttpServer.ApiResponse.ok("{\"ok\":" + isOk(code) + ",\"code\":\"" + code + "\"}");
    }

    /**
     * 與 codeResponse 相同，但同時回報底層胸板／頭部直連串口在呼叫當下是否真的已開啟
     * （caller 經自己內聯的
     * directChestReady()/directHeaderReady() 傳入 ready，見各 center)
     * ）。pure-direct：已不再有 AIDL 綁定；
     * API_ERROR_SUCCEED 表示該幀已寫入 /dev/ttyS1/S3。
     */
    static HttpServer.ApiResponse codeResponseReady(UbxErrorCode.API_ERROR_CODE code, boolean ready) {
        return HttpServer.ApiResponse.ok("{\"ok\":" + isOk(code) + ",\"code\":\"" + code
                + "\",\"bindReady\":" + ready + "}");
    }

    /** 直發＋就緒二合一（之前 8 處 codeResponseReady(directCode(sent), ready) 三層嵌套，
     *  僅 sent 變量／ready 來源不同）。 */
    static HttpServer.ApiResponse sentReadyResponse(boolean sent, boolean ready) {
        return codeResponseReady(directCode(sent), ready);
    }

    // 轉義單一實現見 JsonUtil。保留這個 shim：~60 個 call site 經 MainActivity. 直用，
    // 兼顧 XiaozhiOtaClient activationMessage 帶 literal "\n" 必須 escape 才可以
    // JSON.parse() 的實機背景（詳見 git history）。
    static String jsonSafe(String s) {
        return JsonUtil.esc(s);
    }

    // 胸板 queryChestFirmwareVersion() 保留。

    // -- 胸口升級實作 (48/49/50，鏡像 alpha2services h.a.a$b) ---------------------------
    /** 將原始串口位元組格式化為以空格分隔的大寫十六進位，與上游 SDK 的
     * HelloAlpha 範例對相同回呼所用的格式一致。
     *  手寫 hex 表（chest 幀路徑高頻，省 GC）。 */
    private static final char[] HEX_UPPER = "0123456789ABCDEF".toCharArray();
    static String toHex(byte[] bytes, int len) {
        if (bytes == null || len <= 0) {
            return "(empty)";
        }
        StringBuilder sb = new StringBuilder(len * 3);
        int n = Math.min(len, bytes.length);
        for (int i = 0; i < n; i++) {
            int v = bytes[i] & 0xFF;
            sb.append(HEX_UPPER[v >>> 4]).append(HEX_UPPER[v & 0x0F]);
            if (i < n - 1) {
                sb.append(' ');
            }
        }
        return sb.toString();
    }
}



