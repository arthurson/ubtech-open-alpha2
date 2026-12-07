package com.open.alpha2;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.ubtechinc.alpha.hardware.policy.Alpha2PolicyIo;
import com.ubtechinc.alpha.hardware.policy.FallRecoveryDetector;
import com.ubtechinc.alpha.hardware.ubx.UbxPlayer;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 跌倒自己起身看門狗（fall/*）。
 *
 * <p>app 層、獨立於 policy 會話的看門狗。開啟後會自己開加速度計、在背景每 100ms 看一次機身
 * 傾角；確認穩定躺在 back／front 之後，直接播放機身內建動作 {@code BackStand}（仰躺）／
 * {@code FrontStand}（趴住）。所以就算只是正在播內建動作、正在行路、或者根本沒有 policy session，
 * 都可以自動起身，**不需要 ONNX policy**。</p>
 *
 * <p>安全設計：</p>
 * <ul>
 *   <li>預設關閉，開啟狀態記在 SharedPreferences（重開 app 會繼續生效）。</li>
 *   <li>一定要先見到站直 2 秒先武裝；開啟功能／開機那刻如果已經躺下，不會立即動。</li>
 *   <li>躺穩 {@code dwell_ms}（預設 1500ms）先開始，側躺或者未穩定就不動。</li>
 *   <li>每次跌倒最多 {@code max_attempts}（預設 2）次；動作播不到立即停，不會無限重試。</li>
 *   <li>有 policy 正在運行就保持 DISARMED／放棄今次起身，避免與 {@code PolicyRunner} 自己的
 *       auto-recover 搶控制。</li>
 * </ul>
 *
 * <p>行路跟（顏色／人臉追蹤）經 {@link FallMonitor} 接入：開了行路跟就 {@link #acquire()} 臨時確保
 * 這個看門狗開住（不寫 SharedPreferences，全部 {@link #release()} 後還原），並讀 {@link #fallLevel()}
 * 知道機身有沒有跌低；起身動作仍然由這裡播，行路跟只負責全部停指令與起身後自動繼續。</p>
 *
 * <p>加速度計軸映射已按實機修正（預設 {@code -y+x+z}：sensor y 為前後方向，+y 趴住，-y 仰躺）；BackStand／FrontStand 動作尚未在硬件上確認；
 * 軸映射錯誤會令機身站立時也被判定為跌倒，因此預設關閉。實機測試前請吊住或扶住機身，並先檢查
 * {@code fall/status} 中的 {@code tiltDeg}／{@code side} 是否正確。</p>
 */
public final class FallRecoveryCenter implements FallMonitor {
    private static final String TAG = "FallRecovery";
    private static final String PREFS = "fall_recovery";
    private static final String KEY_ON = "on";
    private static final String KEY_DWELL = "dwell_ms";
    private static final String KEY_MAX = "max_attempts";
    private static final String KEY_AXES = "axes";

    /**
     * 動作本身就會令機身傾角 ≥55° 超過 300ms（按 203 個官方動作逐格 FK 估算，只有「前伸展式」
     * 1509004889922：跪姿、身體前傾、雙手落地，持續 ≥55° 約 16 秒）：正在播這些動作時，看門狗當
     * busy（保持 DISARMED，不放鬆、不起身）；動作完了要站直 armMs 先重新武裝。
     */
    private static final String[] TILT_EXEMPT_ACTIONS = { "1509004889922.ubx" };

    private boolean tiltExemptActionPlaying() {
        try {
            if (!ubxPlayer.isPlaying()) return false;
            String n = ubxPlayer.name();
            for (String e : TILT_EXEMPT_ACTIONS) {
                if (e.equals(n)) return true;
            }
        } catch (Throwable ignore) {
            // 查不到就當沒有豁免：寧願照常偵測。
        }
        return false;
    }

    /** 輪詢間隔：早期放鬆要快（detector 用 nowMs 計時，與輪詢頻率無關）。 */
    private static final long POLL_MS = 25;
    /**
     * 早期放鬆：用快速 EMA 的傾角 ≥ EARLY_RELAX_TILT_DEG 並撐住 EARLY_RELAX_CONFIRM_MS，
     * 就在 detector 確認 FALLEN（55°＋300ms，再加慢 EMA 延遲）之前先卸力。只在 ARMED 才會觸發
     * （起身／policy／豁免動作正在播時 detector 不是 ARMED）。調細會更快保護，但蹲、鞠躬等大幅度
     * 動作會有誤觸（誤觸＝機身立即軟腳）；實機測試時按 fall/status 的 tiltDeg 調整。
     */
    private static final double EARLY_RELAX_TILT_DEG = 60.0;
    private static final long EARLY_RELAX_CONFIRM_MS = 80;
    /**
     * 失重觸發：快速加速度大小 &lt; EARLY_FREEFALL_MS2 撐住 EARLY_FREEFALL_CONFIRM_MS（跌落途中
     * 機身近乎自由落體，gravityBase 會因為大小不在 5–15 而回 null，角度觸發就盲了）。
     */
    private static final double EARLY_FREEFALL_MS2 = 6.0;
    private static final long EARLY_FREEFALL_CONFIRM_MS = 50;
    /** 第二／第三輪補放鬆的間隔與次數。 */
    private static final long RERELAX_INTERVAL_MS = 150;
    private static final int RERELAX_ROUNDS = 2;
    /** 放鬆幀間隔（ms）；22 顆 × 3ms ≈ 66ms。實機有舵機沒有鬆就加大。 */
    private static final long RELAX_FRAME_GAP_MS = 3;
    /** 第一輪放鬆之後補發第二輪的延遲（防胸板 MCU 丟幀／stop 前最後一格位置指令重新上力）。 */
    private static final long RERELAX_DELAY_MS = 120;
    /** 早期放鬆後，如果機身沒有跌到 FALLEN（誤觸），最少保持 relaxed 旗標幾耐先清。 */
    private static final long EARLY_RELAX_HOLD_MS = 2500;
    /**
     * 救援：放鬆後（同一次跌倒）機身傾角 ≥ STUCK_TILT_DEG 持續 RESCUE_AFTER_MS，而 detector 又沒有
     * 自己起身（FAILED／側躺未穩／起身後仍然倒／傾角沒有夠 FALLEN 門檻），就用傾角方向強行播
     * BackStand／FrontStand，最多 RESCUE_MAX 次。
     */
    private static final double STUCK_TILT_DEG = 50.0;
    private static final long RESCUE_AFTER_MS = 4000;
    private static final int RESCUE_MAX = 3;
    /** 誤觸放鬆（沒有跌到 FALLEN）後重新上力的移動時間。 */
    private static final int REENGAGE_MOVE_MS = 400;
    private static final long ACCEL_MAX_AGE_MS = 500;
    /** 起身動作剛開始時 UbxPlayer 可能未這麼快 mark playing；這段時間當它正在運行，避免誤重試。 */
    private static final long RECOVERY_START_GRACE_MS = 1500;

    private final Context appContext;
    private final DeviceStatus deviceStatus;
    private final UbxPlayer ubxPlayer;
    private final ActionDirect actionDirect;
    private final PolicyCenter policyCenter;
    private final UbxApi ubxApi;
    private final SharedPreferences prefs;
    private final FallRecoveryDetector detector;

    private volatile boolean enabled;
    /** 今次跌倒已經放鬆過頭與雙手舵機（id 1–6、17–20；雙腳不放鬆）（回到 ARMED／DISARMED 或重新開啟後清除；同一次跌倒只放鬆一次）。 */
    private volatile boolean relaxed;
    private volatile long relaxedAtMs = -1;
    private volatile long rerelaxAtMs = -1;
    private volatile boolean earlyRelaxed;
    /** 一次跌倒（由放鬆開始，到站回直武裝／誤觸復位為止）。 */
    private volatile boolean fallEpisode;
    private volatile boolean episodeFell;
    private int rescueTries;
    private long stuckSinceMs = -1;
    private long earlyTiltSinceMs = -1;
    private long earlyFreefallSinceMs = -1;
    private int rerelaxLeft;
    private volatile int relaxedServos;
    private volatile String relaxFailed = "";
    private volatile String axesOverride = "";
    private volatile int recoveries;
    private volatile String lastAction = "";
    private volatile long recoveryStartedAtMs = -1;
    private volatile boolean manualRecovery;
    private volatile String lastError = "";
    private volatile String lastEvent = "idle";
    private volatile int generation;
    private volatile Thread worker;
    /** 行路跟臨時要求開住的計數（acquire／release）；sessionEnabled＝這個開關係因為行路跟先開。 */
    private int sessionHolds;
    private boolean sessionEnabled;

    public FallRecoveryCenter(Context context, DeviceStatus deviceStatus, UbxPlayer ubxPlayer,
                              ActionDirect actionDirect, PolicyCenter policyCenter, UbxApi ubxApi) {
        this.appContext = context.getApplicationContext();
        this.deviceStatus = deviceStatus;
        this.ubxPlayer = ubxPlayer;
        this.actionDirect = actionDirect;
        this.policyCenter = policyCenter;
        this.ubxApi = ubxApi;
        this.prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);

        FallRecoveryDetector.Config c = new FallRecoveryDetector.Config();
        c.dwellMs = clamp(prefs.getInt(KEY_DWELL, (int) c.dwellMs), 500, 10000);
        c.maxAttempts = clamp(prefs.getInt(KEY_MAX, c.maxAttempts), 1, 5);
        String ax = prefs.getString(KEY_AXES, "");
        this.axesOverride = validAxesOrEmpty(ax);
        this.detector = new FallRecoveryDetector(c);
        this.enabled = prefs.getBoolean(KEY_ON, false);
        if (this.enabled) {
            if (!deviceStatus.hasAccelerometer()) {
                this.enabled = false;
                this.lastError = "no accelerometer sensor on this device";
                prefs.edit().putBoolean(KEY_ON, false).apply();
                Log.w(TAG, "fall recovery disabled: no accelerometer");
            } else {
                startWorker();
                Log.i(TAG, "fall recovery auto-started from preferences");
            }
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static String validAxesOrEmpty(String s) {
        if (s == null || s.isEmpty()) return "";
        try {
            Alpha2PolicyIo.parseAxes(s);
            return s;
        } catch (IllegalArgumentException e) {
            Log.w(TAG, "ignoring bad accel axes '" + s + "': " + e.getMessage());
            return "";
        }
    }

    // -- 開關／設定 ----------------------------------------------------------

    private synchronized void startWorker() {
        final int gen = ++generation;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { loop(gen); }
        }, "FallRecovery");
        t.setDaemon(true);
        worker = t;
        t.start();
    }

    private synchronized void stopWorker() {
        generation++;
        Thread t = worker;
        worker = null;
        if (t != null) t.interrupt();
    }

    /** onDestroy 用：停止背景 thread，但保留 SharedPreferences 的開啟狀態（下次啟動自動恢復）。 */
    public synchronized void shutdown() {
        enabled = false;
        stopWorker();
    }

    private synchronized String setEnabledInternal(boolean on) {
        if (on == enabled) {
            // 用戶明確要求開（可能只是行路跟臨時開住）：記落偏好，行路跟 release 後不要關。
            if (on) prefs.edit().putBoolean(KEY_ON, true).apply();
            return null;
        }
        if (on && !deviceStatus.hasAccelerometer()) {
            return "no accelerometer sensor on this device";
        }
        enabled = on;
        if (on) {
            recoveries = 0;
            lastError = "";
            lastEvent = "enabled";
            relaxed = false;
            detector.reset();
            ensureAccel();
            startWorker();
        } else {
            lastEvent = "disabled";
            stopWorker();
        }
        prefs.edit().putBoolean(KEY_ON, enabled).apply();
        publish();
        Log.i(TAG, "fall recovery " + (on ? "enabled" : "disabled"));
        return null;
    }

    private void ensureAccel() {
        if (!deviceStatus.hasAccelerometer() || deviceStatus.isAccelerometerEnabled()) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            deviceStatus.setAccelerometerEnabled(true);
        } else {
            Map<String, String> q = new HashMap<String, String>();
            q.put("on", "true");
            deviceStatus.accelerometerSet(q);
        }
    }

    // -- FallMonitor（行路跟用）---------------------------------------------

    /**
     * FALL_OK＝看門狗開住、已武裝（見過站直）、加速度計有數據；FALL_DOWN＝跌低／起身中／起身失敗
     *（FALLEN／RECOVERING／FAILED）；其餘（未開、未武裝、看不到加速度計）＝FALL_NOT_READY：
     * 不懂偵測跌倒，行路跟不會行。
     */
    @Override
    public int fallLevel() {
        if (!enabled || worker == null) return ColorTrackPlanner.FALL_NOT_READY;
        switch (detector.state()) {
            case FALLEN:
            case RECOVERING:
            case FAILED:
                return ColorTrackPlanner.FALL_DOWN;
            case ARMED:
                return deviceStatus.accelSmoothed(ACCEL_MAX_AGE_MS) != null
                        ? ColorTrackPlanner.FALL_OK : ColorTrackPlanner.FALL_NOT_READY;
            default:
                return ColorTrackPlanner.FALL_NOT_READY;
        }
    }

    @Override
    public String fallState() {
        if (!enabled || worker == null) return "off";
        FallRecoveryDetector.State st = detector.state();
        if (st == FallRecoveryDetector.State.ARMED && deviceStatus.accelSmoothed(ACCEL_MAX_AGE_MS) == null) {
            return "noAccel";
        }
        return st.name().toLowerCase(Locale.US);
    }

    /** 行路跟期間確保看門狗開住（可重入計數，不寫 SharedPreferences）。 */
    @Override
    public synchronized String acquire() {
        if (!enabled && !deviceStatus.hasAccelerometer()) {
            return "no accelerometer sensor on this device";
        }
        sessionHolds++;
        if (!enabled) {
            enabled = true;
            sessionEnabled = true;
            recoveries = 0;
            lastError = "";
            lastEvent = "enabled (walk follow)";
            detector.reset();
            ensureAccel();
            startWorker();
            publish();
            Log.i(TAG, "fall recovery enabled for walk follow (not persisted)");
        }
        return null;
    }

    /** 最後一個 release：如果看門狗只是因為行路跟先開（偏好沒有開），就關回。 */
    @Override
    public synchronized void release() {
        if (sessionHolds > 0) sessionHolds--;
        if (sessionHolds == 0 && sessionEnabled) {
            sessionEnabled = false;
            if (!prefs.getBoolean(KEY_ON, false)) {
                enabled = false;
                lastEvent = "disabled (walk follow ended)";
                stopWorker();
                publish();
                Log.i(TAG, "fall recovery disabled again (walk follow ended)");
            }
        }
    }

    // -- HTTP ----------------------------------------------------------------

    public HttpServer.ApiResponse statusResponse() {
        FallRecoveryDetector.Config c = detector.config();
        String err = detector.lastError();
        if (err.isEmpty()) err = lastError;
        StringBuilder sb = new StringBuilder("{\"ok\":true");
        sb.append(",\"enabled\":").append(enabled);
        sb.append(",\"walkFollowHolds\":").append(sessionHolds);
        sb.append(",\"relaxed\":").append(relaxed);
        sb.append(",\"relaxedServos\":").append(relaxedServos);
        sb.append(",\"relaxFailed\":\"").append(JsonUtil.esc(relaxFailed)).append('"');
        sb.append(",\"state\":\"").append(detector.state().name()).append('"');
        sb.append(",\"side\":\"").append(JsonUtil.esc(detector.side())).append('"');
        sb.append(",\"tiltDeg\":").append(num(detector.tiltDeg()));
        sb.append(",\"recoveries\":").append(recoveries);
        sb.append(",\"attempts\":").append(detector.attempts());
        sb.append(",\"maxAttempts\":").append(c.maxAttempts);
        sb.append(",\"dwellMs\":").append(c.dwellMs);
        sb.append(",\"axes\":\"").append(JsonUtil.esc(effectiveAxes())).append('"');
        sb.append(",\"axesOverride\":\"").append(JsonUtil.esc(axesOverride)).append('"');
        sb.append(",\"accelAvailable\":").append(deviceStatus.hasAccelerometer());
        sb.append(",\"accelEnabled\":").append(deviceStatus.isAccelerometerEnabled());
        sb.append(",\"accelValid\":").append(deviceStatus.accelSmoothed(ACCEL_MAX_AGE_MS) != null);
        sb.append(",\"policyRunning\":").append(policyCenter.policyRunning());
        sb.append(",\"actionPlaying\":").append(actionDirect.isPlaying());
        sb.append(",\"backStandAvailable\":").append(actionDirect.hasAction("BackStand"));
        sb.append(",\"frontStandAvailable\":").append(actionDirect.hasAction("FrontStand"));
        sb.append(",\"lastAction\":\"").append(JsonUtil.esc(lastAction)).append('"');
        sb.append(",\"lastEvent\":\"").append(JsonUtil.esc(detector.lastEvent())).append('"');
        sb.append(",\"lastError\":\"").append(JsonUtil.esc(err)).append('"');
        sb.append('}');
        return HttpServer.ApiResponse.ok(sb.toString());
    }

    /**
     * fall/set：{@code on}、{@code dwell_ms}（500–10000）、{@code max_attempts}（1–5）、
     * {@code axes}（留空則使用預設 {@code -y+x+z}，sensor y 為前後方向：+y 趴住，-y 仰躺）。全部為選填；未傳入則保持現值。
     */
    public synchronized HttpServer.ApiResponse setResponse(Map<String, String> query) {
        boolean on = ApiValidator.optionalBoolean(query, "on", enabled);
        int dwell = ApiValidator.optionalIntRange(query, "dwell_ms", 500, 10000, (int) detector.config().dwellMs);
        int max = ApiValidator.optionalIntRange(query, "max_attempts", 1, 5, detector.config().maxAttempts);
        String ax = ApiValidator.optional(query, "axes", axesOverride);
        if (!ax.isEmpty()) {
            try {
                Alpha2PolicyIo.parseAxes(ax);
            } catch (IllegalArgumentException e) {
                return HttpServer.ApiResponse.badRequest(e.getMessage());
            }
        }

        FallRecoveryDetector.Config c = detector.config();
        boolean detectorChanged = c.dwellMs != dwell || c.maxAttempts != max;
        if (detectorChanged) {
            c.dwellMs = dwell;
            c.maxAttempts = max;
            try {
                detector.setConfig(c);
            } catch (IllegalArgumentException e) {
                return HttpServer.ApiResponse.badRequest(e.getMessage());
            }
            lastEvent = "config";
        }
        axesOverride = ax;
        prefs.edit()
                .putInt(KEY_DWELL, dwell)
                .putInt(KEY_MAX, max)
                .putString(KEY_AXES, ax)
                .apply();

        String err = setEnabledInternal(on);
        if (err != null) return HttpServer.ApiResponse.badRequest(err);
        publish();
        return statusResponse();
    }

    /**
     * fall/recover：手動立即起身。{@code side=back|front} 可選（不傳就用偵測到的最後一面）。
     * 就算看門狗關閉都用得，方便扶正／測試 BackStand／FrontStand 動作。
     */
    public HttpServer.ApiResponse recoverResponse(Map<String, String> query) {
        String side = ApiValidator.optionalEnum(query, "side", new String[] {"back", "front"}, detector.side());
        if (side == null || side.isEmpty()) {
            return HttpServer.ApiResponse.badRequest("not lying on back/front (side unknown); give side=back or side=front");
        }
        String err = startGetUpNow(side, false);
        if (err != null) return HttpServer.ApiResponse.badRequest(err);
        return statusResponse();
    }

    /** fall/reset：清除 FAILED／錯誤，重新由 DISARMED 開始（要再見到站直才會武裝）。 */
    public synchronized HttpServer.ApiResponse resetResponse() {
        detector.reset();
        lastError = "";
        lastEvent = "reset";
        publish();
        return statusResponse();
    }

    // -- 內部 ----------------------------------------------------------------

    private String effectiveAxes() {
        String a = axesOverride;
        if (a == null || a.isEmpty()) a = FallRecoveryDetector.DEFAULT_AXES;
        return a;
    }

    private String startGetUpNow(String side, boolean auto) {
        String action = FallRecoveryDetector.getUpAction(side);
        String err = null;
        if (action.isEmpty()) {
            err = "not lying on back/front (side unknown); give side=back or side=front";
        } else if (!actionDirect.hasAction(action)) {
            err = action + " action not found in /sdcard/actions";
        } else if (actionDirect.playActionDirect(action)
                != UbxErrorCode.API_ERROR_CODE.API_ERROR_SUCCEED) {
            err = "cannot start " + action + " action";
        }
        if (err == null) {
            rerelaxAtMs = -1;
            earlyTiltSinceMs = -1;
            recoveries++;
            recoveryStartedAtMs = SystemClock.elapsedRealtime();
            manualRecovery = !auto;
            lastAction = action;
            lastError = "";
            lastEvent = auto ? "auto recovery started (" + action + ")" : "manual recovery started (" + action + ")";
            Log.i(TAG, lastEvent);
        } else {
            manualRecovery = false;
            lastError = err;
            lastEvent = (auto ? "auto" : "manual") + " recovery failed";
            Log.w(TAG, "get-up " + side + " not started: " + err);
        }
        publish();
        return err;
    }

    /**
     * 跌倒立即放鬆（保護舵機）：先全部停動作／步態（否則正在播放的下一格位置指令會立即重新上力），
     * 再對全部舵機卸力。之後 detector 照常等躺穩 dwellMs，由 startGetUpNow() 播 BackStand／
     * FrontStand 重新上力起身——放鬆與起身是同一次跌倒的兩個階段。
     */
    /**
     * UbxPlayer.stop() 會 join 播放線程（最多 2 秒×2），不可以擋住卸力：先在背景線程 stop
     * （它一開始就 interrupt 播放線程），主線程立即發放鬆幀；之後再補發幾輪，蓋住 stop 完成前
     * 播放線程可能多發的最後一格位置指令。
     */
    private void stopPlayerAsync() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    ubxPlayer.stop();
                } catch (Throwable e) {
                    Log.w(TAG, "async stop player failed", e);
                }
            }
        }, "FallRelaxStop");
        t.setDaemon(true);
        t.start();
    }

    private void relaxAfterFall(boolean early) {
        long t0 = SystemClock.elapsedRealtime();
        stopPlayerAsync();
        StringBuilder failed = new StringBuilder();
        int n = ubxApi.relaxAllServosFast(RELAX_FRAME_GAP_MS, true, failed);
        long now = SystemClock.elapsedRealtime();
        relaxedServos = n;
        relaxFailed = failed.toString();
        relaxed = true;
        earlyRelaxed = early;
        fallEpisode = true;
        episodeFell = !early;
        rescueTries = 0;
        stuckSinceMs = -1;
        relaxedAtMs = now;
        rerelaxLeft = RERELAX_ROUNDS;
        rerelaxAtMs = now + RERELAX_DELAY_MS;
        lastEvent = (early ? "tilting: servos relaxed early" : "fallen: servos relaxed")
                + " (" + (now - t0) + "ms)";
        Log.i(TAG, lastEvent + " relaxed=" + n + " failed=[" + failed + "]");
        publish();
    }

    /** 補放鬆：只在仍然 relaxed 而且沒有開始起身的時候先補，共 RERELAX_ROUNDS 輪。 */
    private void rerelaxIfDue(long now) {
        if (rerelaxAtMs < 0 || now < rerelaxAtMs) return;
        FallRecoveryDetector.State ds = detector.state();
        if (!relaxed || rerelaxLeft <= 0 || ds == FallRecoveryDetector.State.RECOVERING
                || manualRecovery || actionDirect.isPlaying()) {
            rerelaxAtMs = -1;
            return;
        }
        StringBuilder failed = new StringBuilder();
        ubxApi.relaxAllServosFast(RELAX_FRAME_GAP_MS, false, failed);
        rerelaxLeft--;
        rerelaxAtMs = rerelaxLeft > 0 ? now + RERELAX_INTERVAL_MS : -1;
        Log.i(TAG, "re-relax done failed=[" + failed + "]");
    }

    /** RECOVERING 期間：起身動作是否還正在運行（開頭給一點點 grace 等 UbxPlayer mark playing）。 */
    private boolean recoveryActionActive(long nowMs) {
        if (actionDirect.isPlaying()) return true;
        return recoveryStartedAtMs > 0 && nowMs - recoveryStartedAtMs < RECOVERY_START_GRACE_MS;
    }

    private void loop(int gen) {
        String lastState = "";
        String lastPublishedEvent = "";
        while (enabled && gen == generation) {
            try {
                ensureAccel();
                long now = SystemClock.elapsedRealtime();

                double[] a = deviceStatus.accelSmoothed(ACCEL_MAX_AGE_MS);
                double[] gravity = null;
                if (a != null) {
                    double qYaw = 0, qPitch = 0;
                    int[] pose = ubxPlayer.pose();
                    if (pose != null && pose.length >= 20) {
                        try {
                            double[] q = Alpha2PolicyIo.servoToQ(pose);
                            qYaw = q[18];
                            qPitch = q[19];
                        } catch (RuntimeException ignore) {
                            // 位姿不完整：當頭部 0/0，寧願照用重力方向都不要完全停偵測。
                        }
                    }
                    try {
                        gravity = Alpha2PolicyIo.gravityBase(a,
                                Alpha2PolicyIo.parseAxes(effectiveAxes()), qYaw, qPitch);
                    } catch (IllegalArgumentException e) {
                        lastError = "bad accel axes: " + e.getMessage();
                        gravity = null;
                    }
                }

                // 快速傾角（只用來早期放鬆觸發；看不到就當沒有）。
                double fastTilt = Double.NaN;
                double fastMag = Double.NaN;
                double[] af = deviceStatus.accelFast(ACCEL_MAX_AGE_MS);
                if (af != null) {
                    fastMag = Math.sqrt(af[0] * af[0] + af[1] * af[1] + af[2] * af[2]);
                    try {
                        int[] pose2 = ubxPlayer.pose();
                        double fy = 0, fp = 0;
                        if (pose2 != null && pose2.length >= 20) {
                            double[] q2 = Alpha2PolicyIo.servoToQ(pose2);
                            fy = q2[18];
                            fp = q2[19];
                        }
                        double[] gf = Alpha2PolicyIo.gravityBase(af,
                                Alpha2PolicyIo.parseAxes(effectiveAxes()), fy, fp);
                        if (gf != null) fastTilt = Math.toDegrees(Alpha2PolicyIo.tiltRad(gf));
                    } catch (RuntimeException ignore) {
                        // 讀不到就不觸發早期放鬆，照用 detector 慢路徑。
                    }
                }
                boolean policyRunning = policyCenter.policyRunning();
                // 起身途中如果有 policy 開始控制：放棄今次起身（PolicyCenter 會停了我們個動作），
                // 等 policy 完結、機身站回直先重新武裝。
                if (policyRunning && detector.state() == FallRecoveryDetector.State.RECOVERING) {
                    detector.fail("policy started; watchdog gave way");
                }
                // 手動 fall/recover 的動作播完（或超過 grace）就清旗；避免之後的普通動作
                // （例如跳舞）令 detector 長期 DISARMED。
                if (manualRecovery && !actionDirect.isPlaying()
                        && now - recoveryStartedAtMs >= RECOVERY_START_GRACE_MS) {
                    manualRecovery = false;
                }
                boolean actionActive = manualRecovery
                        || (detector.state() == FallRecoveryDetector.State.RECOVERING
                            && recoveryActionActive(now));
                // 起身動作正在播（自動或手動）／有 policy 控制：非 RECOVERING 時 detector 保持
                // DISARMED，避免搶控制或者手動 fall/recover 之後再自動重複播。
                boolean busy = actionActive
                        || tiltExemptActionPlaying()
                        || (policyRunning && detector.state() != FallRecoveryDetector.State.RECOVERING);
                FallRecoveryDetector.Event ev = detector.update(now, gravity, busy);
                FallRecoveryDetector.State ds = detector.state();
                double slowTilt = (gravity != null)
                        ? Math.toDegrees(Alpha2PolicyIo.tiltRad(gravity)) : Double.NaN;
                if (fallEpisode && (ds == FallRecoveryDetector.State.FALLEN
                        || ds == FallRecoveryDetector.State.RECOVERING
                        || ds == FallRecoveryDetector.State.FAILED)) {
                    episodeFell = true;
                }
                // 結束一次跌倒：站回直武裝（ARMED）；或者 DISARMED 但已經站直（例如 policy／豁免動作令
                // detector busy）。早期放鬆後如果 EARLY_RELAX_HOLD_MS 都沒有跌到 FALLEN（誤觸），手／頭還
                // 軟住，要重新上力，否則會「放鬆了但不懂起身」。
                if (fallEpisode) {
                    boolean ended = false;
                    boolean reengage = false;
                    boolean upright = !Double.isNaN(slowTilt) && slowTilt < 30.0;
                    if (ds == FallRecoveryDetector.State.ARMED) {
                        if (!earlyRelaxed || now - relaxedAtMs >= EARLY_RELAX_HOLD_MS) {
                            if (episodeFell) {
                                ended = true;            // 已經起身（getup 動作已重新上力）
                            } else if (upright) {
                                ended = true;
                                reengage = true;         // 誤觸：沒有跌過，只是手／頭軟
                            }
                        }
                    } else if (ds == FallRecoveryDetector.State.DISARMED && !manualRecovery
                            && !actionDirect.isPlaying() && upright
                            && (episodeFell || now - relaxedAtMs >= EARLY_RELAX_HOLD_MS)) {
                        ended = true;
                        reengage = !episodeFell;
                    }
                    if (ended) {
                        relaxed = false;
                        earlyRelaxed = false;
                        fallEpisode = false;
                        episodeFell = false;
                        rescueTries = 0;
                        stuckSinceMs = -1;
                        rerelaxAtMs = -1;
                        if (reengage) {
                            int n = ubxApi.reengageRelaxedServos(REENGAGE_MOVE_MS);
                            lastEvent = "early relax false alarm: servos re-engaged (" + n + ")";
                            Log.i(TAG, lastEvent);
                            publish();
                        }
                    }
                }
                // 救援：放鬆後 detector 沒有（或者起身失敗後沒有再）自己起身，機身一直倒住。
                if (fallEpisode && ds != FallRecoveryDetector.State.RECOVERING
                        && ds != FallRecoveryDetector.State.FALLEN
                        && !manualRecovery && !policyRunning && !actionDirect.isPlaying()
                        && !Double.isNaN(slowTilt) && slowTilt >= STUCK_TILT_DEG
                        && rescueTries < RESCUE_MAX) {
                    if (stuckSinceMs < 0) stuckSinceMs = now;
                    if (now - stuckSinceMs >= RESCUE_AFTER_MS) {
                        stuckSinceMs = now;
                        String rs = detector.side();
                        if (rs == null || rs.isEmpty()) rs = Alpha2PolicyIo.lyingKind(gravity);
                        if (rs == null || rs.isEmpty()) {
                            // 側躺／未穩：用較闊鬆的 |g_x|≥0.5 選方向。
                            if (gravity[0] <= -0.5) rs = Alpha2PolicyIo.LYING_BACK;
                            else if (gravity[0] >= 0.5) rs = Alpha2PolicyIo.LYING_FRONT;
                            else rs = "";
                        }
                        if (!rs.isEmpty()) {
                            rescueTries++;
                            String err = startGetUpNow(rs, false);
                            lastEvent = "rescue get-up " + rescueTries + "/" + RESCUE_MAX
                                    + " (" + rs + ")" + (err == null ? "" : " failed: " + err);
                            Log.i(TAG, lastEvent + " tilt=" + num(slowTilt));
                            publish();
                        }
                    }
                } else {
                    stuckSinceMs = -1;
                }
                // 早期放鬆：detector 還 ARMED（站直武裝過、沒有起身／policy／豁免動作）才會試。
                // 兩個條件任何一個撐夠時間就卸力：絕對傾角、失重。
                if (ds == FallRecoveryDetector.State.ARMED && !relaxed) {
                    boolean byTilt = !Double.isNaN(fastTilt) && fastTilt >= EARLY_RELAX_TILT_DEG;
                    boolean byFree = !Double.isNaN(fastMag) && fastMag < EARLY_FREEFALL_MS2;
                    earlyTiltSinceMs = byTilt ? (earlyTiltSinceMs < 0 ? now : earlyTiltSinceMs) : -1;
                    earlyFreefallSinceMs = byFree ? (earlyFreefallSinceMs < 0 ? now : earlyFreefallSinceMs) : -1;
                    String why = null;
                    if (earlyTiltSinceMs >= 0 && now - earlyTiltSinceMs >= EARLY_RELAX_CONFIRM_MS) {
                        why = "tilt " + num(fastTilt) + "deg";
                    } else if (earlyFreefallSinceMs >= 0 && now - earlyFreefallSinceMs >= EARLY_FREEFALL_CONFIRM_MS) {
                        why = "freefall |a|=" + num(fastMag);
                    }
                    if (why != null) {
                        earlyTiltSinceMs = -1;
                        earlyFreefallSinceMs = -1;
                        Log.i(TAG, "early relax trigger: " + why);
                        relaxAfterFall(true);
                    }
                } else {
                    earlyTiltSinceMs = -1;
                    earlyFreefallSinceMs = -1;
                }
                if (!relaxed && ds == FallRecoveryDetector.State.FALLEN) {
                    // 慢路徑保底：確認跌倒還未放鬆過就立即放鬆；起身動作由下面照舊播。
                    relaxAfterFall(false);
                } else if (relaxed && ds == FallRecoveryDetector.State.FALLEN && earlyRelaxed) {
                    earlyRelaxed = false;  // 已經確認跌倒，之後照正常 FALLEN 流程
                }
                rerelaxIfDue(now);
                if (ev == FallRecoveryDetector.Event.START_RECOVERY) {
                    String side = detector.side();
                    String err = startGetUpNow(side, true);
                    detector.onRecoveryStarted(err == null, err);
                }

                String st = detector.state().name();
                String evText = detector.lastEvent();
                if (!st.equals(lastState) || !evText.equals(lastPublishedEvent)) {
                    lastState = st;
                    lastPublishedEvent = evText;
                    publish();
                }
                Thread.sleep(POLL_MS);
            } catch (InterruptedException ie) {
                return;
            } catch (Throwable t) {
                lastError = "watchdog error: " + t;
                Log.w(TAG, "fall watchdog loop error", t);
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    private void publish() {
        try {
            EventBus.get().publish("fall_recovery", statusResponse().body);
        } catch (Throwable t) {
            Log.w(TAG, "publish failed", t);
        }
    }

    private static String num(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "null";
        return String.format(Locale.US, "%.1f", v);
    }
}
