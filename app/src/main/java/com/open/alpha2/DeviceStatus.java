package com.open.alpha2;

import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.SystemClock;
import android.text.format.Formatter;
import android.util.Log;

import com.ubtechinc.alpha.hardware.ubx.UbxPlayer;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 裝置狀態直讀：WiFi／藍牙（標準 Android framework，不經機身服務）、
 * 胸板 0x80 電量（Android battery fallback，含低電量自動蹲下）+ battery/status、
 * accelerometer set/get +
 * SensorEventListener、handleApi status 健康聚合 (statusResponse)。
 * 低電量蹲下經傳入的同一個 ActionDirect；synchronized 鎖用自己
 * (調用方全部經同一個 instance，互斥等價；見 AudioCenter 同例)。
 * reboot 無（App 無 REBOOT 權限，實機 verified 永遠 SecurityException)；
 * TtsCenter readiness 經傳入的同一個 instance 讀。
 */
public final class DeviceStatus implements SensorEventListener {
    private static final String TAG = "DeviceStatus";

    private final Context appContext;
    private final Handler mainHandler;
    private final ActionDirect actionDirect;
    private final UbxPlayer ubxPlayer;
    private final TtsCenter ttsCenter;

    public DeviceStatus(Context context, Handler mainHandler, ActionDirect actionDirect,
            UbxPlayer ubxPlayer, TtsCenter ttsCenter) {
        this.appContext = context.getApplicationContext();
        this.mainHandler = mainHandler;
        this.actionDirect = actionDirect;
        this.ubxPlayer = ubxPlayer;
        this.ttsCenter = ttsCenter;
        // 原 registerGestureController() 那兩行搬入：sensorManager 經 appContext
        // 拿到的和 Activity 那個是同一個 service (audioManager 不動，留在手勢那邊)。
        sensorManager = (SensorManager) appContext.getSystemService(Context.SENSOR_SERVICE);
        accelerometerSensor = sensorManager != null
                ? sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) : null;
    }

    public HttpServer.ApiResponse wifiStatus() {
        try {
            WifiManager wm = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            boolean enabled = wm.isWifiEnabled();
            String ssid = "";
            int ipInt = 0;
            if (wm.getConnectionInfo() != null) {
                ssid = wm.getConnectionInfo().getSSID();
                ipInt = wm.getConnectionInfo().getIpAddress();
            }
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"enabled\":" + enabled
                    + ",\"ssid\":\"" + MainActivity.jsonSafe(ssid) + "\",\"ip\":\""
                    + Formatter.formatIpAddress(ipInt) + "\"}");
        } catch (Exception e) {
            return HttpServer.ApiResponse.error(String.valueOf(e.getMessage()));
        }
    }

    public HttpServer.ApiResponse btStatus() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) {
                // 形狀同有 adapter 一致（enabled/name 恒在），免調用方逐鍵判空。
                return HttpServer.ApiResponse.ok("{\"ok\":true,\"available\":false,\"enabled\":false,\"name\":\"\"}");
            }
            boolean enabled = adapter.isEnabled();
            String name = adapter.getName();
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"available\":true,\"enabled\":" + enabled
                    + ",\"name\":\"" + MainActivity.jsonSafe(name) + "\"}");
        } catch (Exception e) {
            return HttpServer.ApiResponse.error(String.valueOf(e.getMessage()));
        }
    }

    /** 語音 FUNCTION 共用：開/關藍牙（API22 經 BluetoothAdapter.enable()/disable()
     *  仍有效；要 BLUETOOTH_ADMIN，見 Manifest）。回 true=已達目標狀態，
     *  false=無 adapter 或系統拒絕。任意線程可調。 */
    public boolean setBluetoothEnabled(boolean on) {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return false;
            if (on == adapter.isEnabled()) return true;
            return on ? adapter.enable() : adapter.disable();
        } catch (SecurityException se) {
            Log.w(TAG, "setBluetoothEnabled permission denied", se);
            return false;
        } catch (Exception e) {
            Log.w(TAG, "setBluetoothEnabled failed", e);
            return false;
        }
    }

    /** 語音 FUNCTION 共用：開/關無線網路（經 WifiManager.setWifiEnabled；
     *  要 CHANGE_WIFI_STATE，見 Manifest）。回 true=已達目標狀態或調用成功，
     *  false=無服務或系統拒絕。任意線程可調。 */
    public boolean setWifiEnabled(boolean on) {
        try {
            WifiManager wm = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return false;
            if (on == wm.isWifiEnabled()) return true;
            return wm.setWifiEnabled(on);
        } catch (SecurityException se) {
            Log.w(TAG, "setWifiEnabled permission denied", se);
            return false;
        } catch (Exception e) {
            Log.w(TAG, "setWifiEnabled failed", e);
            return false;
        }
    }

    // -- Battery/charging -----------------------------------------------------
    //
    // Alpha2 嘅真電量嚟自胸板 MCU，唔係 Android BatteryManager：實機
    // `dumpsys battery` 係 present:false / level:100 / voltage:0（AOSP 冇 battery
    // device 嘅 placeholder，見 docs/capabilities.md "Battery and charging"）。
    // 胸板每 ~6.2s 主動上報 CHEST_SEND_POWER（cmd 0x80）：
    //   F8 8F 0A 00 00 80 | 01 <percent> <charging> | SUM ED
    // param[1] = 電量 0-100，param[2] = 充電 flag（Alpha2OpenSdk hardware.md 嘅
    // 56% 放電樣本係 00；本機插電 99-100% 樣本係 01）。0x80 由
    // MainActivity.onDirectChestFrame() 拆好後交落 onChestPower()。
    //
    // Android ACTION_BATTERY_CHANGED 只留作冇胸板數據時嘅 fallback（其他 hardware
    // revision／測試環境），而且 present=false 時完全唔採用，避免將 placeholder
    // 嘅 100% 當真電量 publish 出去。
    private BroadcastReceiver batteryReceiver;
    private final Object batteryLock = new Object();
    /** 收過至少一次胸板 0x80；之後 Android battery 唔可以覆蓋。 */
    private volatile boolean chestPowerSeen = false;
    private volatile String batterySource = "unknown";
    /**
     * 低電量兩級鎖（電量來自胸板 0x80，每 ~6s 一次）：
     * <ul>
     * <li>第一級「運動鎖」：電量 ≤ {@link #LOW_BATT_LOCK_PCT}% 且未充電 → 蹲低，並停晒所有會郁舵機嘅
     *     上層邏輯（追蹤、行路 follower、行路、policy…）；開始充電或電量 &gt;
     *     {@link #LOW_BATT_RELEASE_PCT}% 先解鎖。</li>
     * <li>第二級「全停鎖」：電量 &lt; {@link #FULL_LOCK_PCT}% 且未充電 → 再停 LED／TTS／音頻
     *     (speaker)／鏡頭／mic／小智；開始充電或電量 &gt; {@link #FULL_RELEASE_PCT}% 解鎖。</li>
     * </ul>
     * 舵機層攔截見 MotionLock／DirectChestController／UbxPlayer。
     */
    static final int LOW_BATT_LOCK_PCT = 10;
    static final int LOW_BATT_RELEASE_PCT = 15;
    static final int FULL_LOCK_PCT = 5;
    static final int FULL_RELEASE_PCT = 10;
    /** 低電量蹲低用「蹲下」（1514366181328，蹲低唔企返起身）。 */
    static final String LOW_BATT_SQUAT_ACTION_ID = "1514366181328";
    private boolean batteryLowLocked = false;
    private boolean batteryFullLocked = false;
    /** 蹲下動作已成功啟動（失敗就喺下一次胸板上報 ~6s 重試，鎖住期間一直試到成功）。 */
    private volatile boolean lowBattSquatStarted = false;
    private final java.util.concurrent.atomic.AtomicBoolean lowBattSquatBusy =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** MainActivity 注入：鎖定時停各個 Center（DeviceStatus 唔直接認識佢哋）。喺 worker 線程呼叫。 */
    public interface LowBatteryHooks {
        /** 第一級：停追蹤／行路 follower／行路／policy 等會郁舵機嘅上層邏輯。 */
        void onMotionLock();
        /** 第二級（全停鎖已生效、LED 閘暫時繞過）：熄 LED。 */
        void onFullLockLedOff();
        /** 第二級：停 TTS／音頻／鏡頭／mic／小智。 */
        void onFullLockStop();
    }

    private volatile LowBatteryHooks lowBatteryHooks;

    public void setLowBatteryHooks(LowBatteryHooks hooks) {
        lowBatteryHooks = hooks;
    }

    private volatile int lastBatteryLevel = -1;
    private volatile int lastBatteryScale = 100;
    private volatile boolean lastBatteryCharging = false;
    private volatile String lastBatteryStatus = "unknown";

    /** 胸板 0x8D 過熱警示：level + 最後收到時間；30 秒無新 frame 當回落正常。 */
    private static final long TEMP_BEYOND_TIMEOUT_MS = 30000L;
    private volatile int chestTempBeyondLevel = 0;
    private volatile long chestTempBeyondAtMs = 0;

    /**
     * 胸板 CHEST_SEND_POWER（cmd 0x80）上報。由 DirectSerial-* thread 呼叫。
     * payload 係 MainActivity.stripSerialFrame() 拆出嚟嘅
     * {@code [0x80, param0, param1, param2]}；param1=電量%，param2=充電 flag。
     */
    public void onChestPower(int percent, boolean charging) {
        if (percent < 0 || percent > 100) return;
        String status = percent >= 100 ? "full" : (charging ? "charging" : "discharging");
        boolean changed;
        synchronized (batteryLock) {
            changed = !"chest".equals(batterySource)
                    || lastBatteryLevel != percent || lastBatteryScale != 100
                    || lastBatteryCharging != charging || !status.equals(lastBatteryStatus);
            chestPowerSeen = true;
            batterySource = "chest";
            lastBatteryLevel = percent;
            lastBatteryScale = 100;
            lastBatteryCharging = charging;
            lastBatteryStatus = status;
        }
        if (changed) {
            Log.i(TAG, "chest power " + percent + "% charging=" + charging + " (source=chest)");
            publishBatteryEvent();
        }
        // 用戶要求：電量 ≤10%（且不在充電）蹲低並停晒會郁舵機嘅邏輯，充電或 >15% 解鎖；
        // <5% 再停 LED／TTS／音頻／鏡頭，充電或 >10% 解鎖。每次上報（~6s）都行，唔靠「數值有變」。
        maybeLowBatterySquat(percent, charging);
    }

    /**
     * 胸板 0x8D 過熱警示（~5s 一幀，param[0] = level，實測 2）。
     * 只喺 level 變先 publish battery event；30 秒無新 frame 自動回落 0。
     */
    public void onChestTempBeyond(int level) {
        if (level < 0) return;
        boolean changed;
        synchronized (batteryLock) {
            changed = chestTempBeyondLevel != level;
            chestTempBeyondLevel = level;
            chestTempBeyondAtMs = SystemClock.elapsedRealtime();
        }
        if (changed) {
            Log.i(TAG, "chest temp beyond level=" + level);
            publishBatteryEvent();
        }
        if (mainHandler != null) {
            mainHandler.removeCallbacks(tempBeyondClearCheck);
            mainHandler.postDelayed(tempBeyondClearCheck, TEMP_BEYOND_TIMEOUT_MS + 1000L);
        }
    }

    /** 最後一幀 0x8D 之後 30 秒都冇再收到，就當溫度回落正常（0）。 */
    private final Runnable tempBeyondClearCheck = new Runnable() {
        @Override public void run() {
            boolean changed = false;
            synchronized (batteryLock) {
                if (chestTempBeyondLevel != 0
                        && SystemClock.elapsedRealtime() - chestTempBeyondAtMs > TEMP_BEYOND_TIMEOUT_MS) {
                    chestTempBeyondLevel = 0;
                    changed = true;
                }
            }
            if (changed) {
                Log.i(TAG, "chest temp beyond cleared (no 0x8D for " + TEMP_BEYOND_TIMEOUT_MS + "ms)");
                publishBatteryEvent();
            }
        }
    };

    /** 讀目前有效嘅過熱 level（0=正常；>0=警示）。必須喺 batteryLock 內呼叫。 */
    private int currentTempBeyondLocked() {
        if (chestTempBeyondLevel <= 0) return 0;
        if (SystemClock.elapsedRealtime() - chestTempBeyondAtMs > TEMP_BEYOND_TIMEOUT_MS) return 0;
        return chestTempBeyondLevel;
    }

    /**
     * Android battery intent fallback。ACTION_BATTERY_CHANGED 係 sticky broadcast，
     * 註冊即刻有一次。Alpha2 上 present=false，唔可以當真；胸板 0x80 一到就以佢為準。
     */
    public void registerBatteryReceiver() {
        batteryReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (chestPowerSeen) return; // 胸板 0x80 已經有真數據
                boolean present = intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, false);
                int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                if (!present || level < 0 || scale <= 0) {
                    // 冇 battery device：保持 unknown，等胸板 0x80。唔好將 AOSP
                    // placeholder（level=100/scale=100）publish 出去。
                    synchronized (batteryLock) {
                        if (!chestPowerSeen) {
                            batterySource = "unavailable";
                            lastBatteryLevel = -1;
                            lastBatteryScale = 100;
                            lastBatteryCharging = false;
                            lastBatteryStatus = "unknown";
                        }
                    }
                    return;
                }
                int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
                int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                boolean charging;
                synchronized (batteryLock) {
                    if (chestPowerSeen) return; // race: 0x80 喺上面檢查之後到咗
                    batterySource = "android";
                    lastBatteryLevel = level;
                    lastBatteryScale = scale;
                    lastBatteryCharging = (status == BatteryManager.BATTERY_STATUS_CHARGING) || plugged != 0;
                    lastBatteryStatus = batteryStatusName(status);
                    charging = lastBatteryCharging;
                }
                publishBatteryEvent();
                int pct = level * 100 / scale;
                maybeLowBatterySquat(pct, charging);
            }
        };
        appContext.registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
    }

    /** onDestroy 共用：同 MainActivity 舊寫法一樣 guard (null + IllegalArgumentException)。 */
    public void unregisterBatteryReceiver() {
        if (batteryReceiver != null) {
            try {
                appContext.unregisterReceiver(batteryReceiver);
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    private static String batteryStatusName(int status) {
        switch (status) {
            case BatteryManager.BATTERY_STATUS_CHARGING: return "charging";
            case BatteryManager.BATTERY_STATUS_DISCHARGING: return "discharging";
            case BatteryManager.BATTERY_STATUS_FULL: return "full";
            case BatteryManager.BATTERY_STATUS_NOT_CHARGING: return "not_charging";
            default: return "unknown";
        }
    }

    private void publishBatteryEvent() {
        int level;
        int scale;
        boolean charging;
        String status;
        String source;
        int tempBeyond;
        synchronized (batteryLock) {
            level = lastBatteryLevel;
            scale = lastBatteryScale;
            charging = lastBatteryCharging;
            status = lastBatteryStatus;
            source = batterySource;
            tempBeyond = currentTempBeyondLocked();
        }
        EventBus.get().publish("battery", "{\"level\":" + level + ",\"scale\":" + scale
                + ",\"charging\":" + charging + ",\"status\":\"" + status + "\""
                + ",\"tempBeyond\":" + tempBeyond
                + ",\"source\":\"" + source + "\"}");
    }

    /** 兩級低電量鎖狀態機；每次胸板上報都行。5%–10%／10%–15% 為遲滯區：保持原狀態。 */
    private synchronized void maybeLowBatterySquat(int pct, boolean charging) {
        // 第一級：運動鎖＋蹲低
        if (batteryLowLocked) {
            if (charging || pct > LOW_BATT_RELEASE_PCT) {
                batteryLowLocked = false;
                lowBattSquatStarted = false;
                com.ubtechinc.alpha.hardware.MotionLock.unlock();
                Log.i(TAG, "low-battery motion lock released (pct=" + pct + " charging=" + charging + ")");
            } else if (!lowBattSquatStarted) {
                startLowBatterySquat(false); // 上次未成功蹲低：重試
            }
        } else if (!charging && pct >= 0 && pct <= LOW_BATT_LOCK_PCT) {
            batteryLowLocked = true;
            lowBattSquatStarted = false;
            com.ubtechinc.alpha.hardware.MotionLock.lock(LOW_BATT_SQUAT_ACTION_ID);
            Log.w(TAG, "low-battery motion lock engaged (pct=" + pct + ")");
            startLowBatterySquat(true);
        }
        // 第二級：全停鎖
        if (batteryFullLocked) {
            if (charging || pct > FULL_RELEASE_PCT) {
                batteryFullLocked = false;
                com.ubtechinc.alpha.hardware.MotionLock.setFull(false);
                Log.i(TAG, "low-battery full lock released (pct=" + pct + " charging=" + charging + ")");
            }
        } else if (!charging && pct >= 0 && pct < FULL_LOCK_PCT) {
            batteryFullLocked = true;
            com.ubtechinc.alpha.hardware.MotionLock.setFull(true);
            Log.w(TAG, "low-battery full lock engaged (pct=" + pct + ")");
            startFullLockStop();
        }
    }

    private void startLowBatterySquat(final boolean runHooks) {
        if (!lowBattSquatBusy.compareAndSet(false, true)) return;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    LowBatteryHooks h = lowBatteryHooks;
                    if (runHooks && h != null) {
                        try { h.onMotionLock(); } catch (Throwable t) { Log.w(TAG, "onMotionLock failed", t); }
                    }
                    // 先硬停當前動作／行路／policy task（鎖已生效，新幀都會被擋）。
                    ubxPlayer.stop();
                    if (actionDirect.playActionDirect(LOW_BATT_SQUAT_ACTION_ID)
                            == UbxErrorCode.API_ERROR_CODE.API_ERROR_SUCCEED) {
                        lowBattSquatStarted = true;
                    } else {
                        Log.w(TAG, "low-battery squat not started (will retry): " + ubxPlayer.lastError());
                    }
                } finally {
                    lowBattSquatBusy.set(false);
                }
            }
        }, "LowBatterySquat").start();
    }

    private void startFullLockStop() {
        new Thread(new Runnable() {
            @Override public void run() {
                LowBatteryHooks h = lowBatteryHooks;
                if (h == null) return;
                // 全停鎖已生效：熄燈呢步暫時繞過 LED 閘。
                com.ubtechinc.alpha.hardware.MotionLock.enterFullBypass();
                try { h.onFullLockLedOff(); } catch (Throwable t) { Log.w(TAG, "onFullLockLedOff failed", t); }
                finally { com.ubtechinc.alpha.hardware.MotionLock.leaveFullBypass(); }
                try { h.onFullLockStop(); } catch (Throwable t) { Log.w(TAG, "onFullLockStop failed", t); }
            }
        }, "LowBatteryFullStop").start();
    }

    /** /api/battery/status：胸板 0x80 為主，Android battery 只係 fallback。 */
    public HttpServer.ApiResponse batteryStatus() {
        int level;
        int scale;
        boolean charging;
        String status;
        String source;
        int tempBeyond;
        synchronized (batteryLock) {
            level = lastBatteryLevel;
            scale = lastBatteryScale;
            charging = lastBatteryCharging;
            status = lastBatteryStatus;
            source = batterySource;
            tempBeyond = currentTempBeyondLocked();
        }
        return HttpServer.ApiResponse.ok("{\"ok\":true,"
                + "\"level\":" + level + ","
                + "\"scale\":" + scale + ","
                + "\"charging\":" + charging + ","
                + "\"status\":\"" + status + "\","
                + "\"tempBeyond\":" + tempBeyond + ","
                + "\"source\":\"" + source + "\"}");
    }

    /** system/status power 段用 (原直接讀 MainActivity field)。 */
    public int getBatteryLevel() { return lastBatteryLevel; }
    /** system/status power 段用 (原直接讀 MainActivity field)。 */
    public int getBatteryScale() { return lastBatteryScale; }
    /** system/status power 段用 (原直接讀 MainActivity field)。 */
    public boolean isBatteryCharging() { return lastBatteryCharging; }
    /** system/status power 段用 (原直接讀 MainActivity field)。 */
    public String getBatteryStatus() { return lastBatteryStatus; }
    /** 電量來源：chest（胸板 0x80）／android（fallback）／unavailable／unknown。 */
    public String getBatterySource() { return batterySource; }
    /** 胸板 0x8D 過熱警示 level（0=正常；>0=過熱）。 */
    public int getTempBeyond() {
        synchronized (batteryLock) { return currentTempBeyondLocked(); }
    }

    // -- Accelerometer (IMU): standard Android SensorManager, NOT the UBTECH AIDL SDK -
    // see docs/capabilities.md "IMU / accelerometer" in the Alpha2OpenSdk repo and the
    // HelloAlpha example (examples/HelloAlpha), which reads it the same way. The robot's
    // only real motion sensor; readings are gravity-relative (tilt), not true dynamic
    // acceleration. Off by default - only registered while at least one browser tab has
    // it toggled on via the "accelerator/set" endpoint below, so idle sessions don't pay
    // for sensor callbacks/WebSocket traffic nobody is watching.
    private SensorManager sensorManager;
    private Sensor accelerometerSensor;
    private volatile boolean accelerometerEnabled = false;

    // ONNX policy（PolicyCenter）用嘅平滑加速度：每個 sample 更新一次 EMA（alpha 0.1，~100Hz 下
    // 時間常數約 100ms；只想濾走抖動／震動，唔係動態加速度估計）。同 WS 圖表節流無關——節流只影響
    // publish，EMA 喺節流前更新。
    private static final float ACCEL_EMA_ALPHA = 0.1f;
    private final float[] accelEma = new float[3];
    private boolean accelEmaInit = false;
    private long accelEmaAtMs = 0;

    // 跌倒「早期放鬆」專用快速 EMA：alpha 0.5（~100Hz 下時間常數約 2 個 sample ≈ 20ms），
    // 比 ACCEL_EMA_ALPHA 0.1 嘅 ~100ms 慢濾波快好多，等機身一開始傾就睇到；
    // 抖動較大，所以只用嚟做早期觸發（要再撐住一小段時間先郁），唔取代 accelSmoothed。
    private static final float ACCEL_FAST_ALPHA = 0.5f;
    private final float[] accelFast = new float[3];
    private boolean accelFastInit = false;
    private long accelFastAtMs = 0;

    /** 快速平滑加速度 [x,y,z]（m/s²）；未開或讀數過期（&gt; maxAgeMs）回 null。 */
    public double[] accelFast(long maxAgeMs) {
        synchronized (accelEma) {
            if (!accelFastInit) return null;
            if (android.os.SystemClock.elapsedRealtime() - accelFastAtMs > maxAgeMs) return null;
            return new double[] {accelFast[0], accelFast[1], accelFast[2]};
        }
    }

    /** 平滑後加速度 [x,y,z]（m/s²）；sensor 未開或讀數過期（&gt; maxAgeMs）回 null。 */
    public double[] accelSmoothed(long maxAgeMs) {
        synchronized (accelEma) {
            if (!accelEmaInit) return null;
            if (android.os.SystemClock.elapsedRealtime() - accelEmaAtMs > maxAgeMs) return null;
            return new double[] {accelEma[0], accelEma[1], accelEma[2]};
        }
    }

    public boolean hasAccelerometer() { return accelerometerSensor != null; }

    /**
     * Turns the accelerometer feed on/off. Safe to call repeatedly - a no-op if already
     * in the requested state. registerListener()/unregisterListener() must run on a
     * thread with a Looper (per SensorManager's contract) - both are called here on the
     * main thread, matching how the sensorManager used to be set up in
     * MainActivity.registerGestureController() in onCreate().
     */
    public synchronized void setAccelerometerEnabled(boolean enabled) {
        if (sensorManager == null || accelerometerSensor == null) {
            accelerometerEnabled = false;
            return;
        }
        if (enabled == accelerometerEnabled) {
            return;
        }
        if (enabled) {
            // SENSOR_DELAY_NORMAL, not _UI: verified on hardware in the Alpha2OpenSdk
            // HelloAlpha example (see docs/capabilities.md "IMU / accelerometer") - the
            // RK3288's gsensor driver reliably delivers events at this rate. _UI was
            // observed to register successfully but never actually deliver events.
            sensorManager.registerListener(this, accelerometerSensor, SensorManager.SENSOR_DELAY_NORMAL);
        } else {
            sensorManager.unregisterListener(this, accelerometerSensor);
            synchronized (accelEma) { accelEmaInit = false; accelFastInit = false; }
        }
        accelerometerEnabled = enabled;
    }

    // -- SensorEventListener (accelerometer only - see setAccelerometerEnabled()) -------
    private long lastAccelLogMs = 0;
    // WS 節流窗（實測呢部 gsensor ~100Hz 狂洗；逐幀 publish＝main thread JSON＋WS
    // 直寫＋瀏覽器 DOM 齊塞，掣 event 排幾秒，ANR 死（見實機 InputDispatcher
    // spent 2000ms＋ANR Killing logcat）。圖表 10Hz 足夠，用單調鐘量窗。
    private long lastAccelPublishMs = 0;
    private static final long ACCEL_PUBLISH_MIN_INTERVAL_MS = 100;

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() != Sensor.TYPE_ACCELEROMETER) {
            return;
        }
        synchronized (accelEma) {
            if (!accelEmaInit) {
                accelEma[0] = event.values[0];
                accelEma[1] = event.values[1];
                accelEma[2] = event.values[2];
                accelEmaInit = true;
            } else {
                for (int i = 0; i < 3; i++) {
                    accelEma[i] += ACCEL_EMA_ALPHA * (event.values[i] - accelEma[i]);
                }
            }
            if (!accelFastInit) {
                accelFast[0] = event.values[0];
                accelFast[1] = event.values[1];
                accelFast[2] = event.values[2];
                accelFastInit = true;
            } else {
                for (int i = 0; i < 3; i++) {
                    accelFast[i] += ACCEL_FAST_ALPHA * (event.values[i] - accelFast[i]);
                }
            }
            accelEmaAtMs = android.os.SystemClock.elapsedRealtime();
            accelFastAtMs = accelEmaAtMs;
        }
        // Rate-limited (every ~2s) rather than per-sample: confirms whether the sensor
        // itself is actually delivering events at all, without flooding logcat - a
        // normal accelerometer at SENSOR_DELAY_NORMAL fires far more often than that.
        long now = System.currentTimeMillis();
        if (now - lastAccelLogMs > 2000) {
            lastAccelLogMs = now;
            Log.i(TAG, "onSensorChanged firing: x=" + event.values[0]
                    + " y=" + event.values[1] + " z=" + event.values[2]);
        }
        // Published as-is (m/s^2, gravity-relative - see docs/capabilities.md). The
        // browser-side chart/UI is responsible for any smoothing/scaling it wants.
        // 節流後先推（見上面 ANR 註解；用 elapsedRealtime，wall clock 會跳）。
        long tick = android.os.SystemClock.elapsedRealtime();
        if (tick - lastAccelPublishMs < ACCEL_PUBLISH_MIN_INTERVAL_MS) return;
        lastAccelPublishMs = tick;
        EventBus.get().publish("accel", "{\"x\":" + event.values[0]
                + ",\"y\":" + event.values[1]
                + ",\"z\":" + event.values[2] + "}");
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        // No action needed - the Alpha2's accelerometer accuracy is not meaningfully
        // actionable here (see docs/capabilities.md).
    }

    // -- Accelerometer (IMU): standard Android SensorManager, not SDK-gated -
    // see setAccelerometerEnabled()/onSensorChanged() above. Readings stream out
    // as "accel" WebSocket events while enabled, not through this JSON response. -
    public HttpServer.ApiResponse accelerometerSet(Map<String, String> query) {
        final boolean on = ApiValidator.requireBoolean(query, "on");
        // registerListener()/unregisterListener() must run on the thread that
        // owns sensorManager's Looper (the main thread here) - this handler
        // itself runs on an HttpServer worker thread, so hop over via mainHandler
        // and wait for it to actually apply before answering.
        final CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                setAccelerometerEnabled(on);
                latch.countDown();
            }
        });
        boolean done;
        try {
            done = latch.await(2000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            done = false;
        }
        // 等唔到即 main thread 塞住：回 ok:false 等面板撥返掣，唔好呃人話開咗。
        if (!done) {
            return HttpServer.ApiResponse.ok(
                    "{\"ok\":false,\"error\":\"main thread busy, try again\"}");
        }
        if (on && accelerometerSensor == null) {
            return HttpServer.ApiResponse.ok(
                    "{\"ok\":false,\"error\":\"no accelerometer sensor available on this device\"}");
        }
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"enabled\":" + accelerometerEnabled + "}");
    }

    public HttpServer.ApiResponse accelerometerGet() {
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"enabled\":" + accelerometerEnabled
                + ",\"available\":" + (accelerometerSensor != null) + "}");
    }

    /** 調用方係咪 main thread（mapping 物理掣係，HTTP worker 唔係）。 */
    private static boolean onMainThread() {
        try {
            return android.os.Looper.myLooper() == android.os.Looper.getMainLooper();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 映射事件／面板共用：讀加速度計實際開關（自記態）。 */
    public boolean isAccelerometerEnabled() {
        return accelerometerEnabled;
    }

    /** 映射共用：加速度計單鍵 toggle（同 accelerometerSet 同一主線程＋latch 寫法）。
     *  main thread 經物理掣入：post 即回 true，唔等 latch（等自己即 2 秒自塞，
     *  taken 永遠 false 得嚟仲凍結掣事件，見 traces；狀態照翻）。
     *  HTTP worker 照等（回值照實）。回 true＝硬件在且已翻轉（開／關都算做咗）。 */
    public boolean toggleAccelerometer() {
        if (onMainThread()) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    setAccelerometerEnabled(!accelerometerEnabled);
                }
            });
            return accelerometerSensor != null;
        }
        final boolean[] flipped = new boolean[1];
        final CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                setAccelerometerEnabled(!accelerometerEnabled);
                flipped[0] = (accelerometerSensor != null);
                latch.countDown();
            }
        });
        boolean done;
        try {
            done = latch.await(2000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            done = false;
        }
        // 等唔到即 main thread 塞住：回 false 等 taken 照實，唔好呃人。
        if (!done) return false;
        return flipped[0];
    }

    // -- 健康狀態聚合 --
    // chest/header readiness 薄 delegate（實現見 DirectProbes）。
    private boolean directChestReady() {
        return DirectProbes.isChestReady(appContext);
    }

    private boolean directHeaderReady() {
        return DirectProbes.isHeadReady(appContext);
    }

    public HttpServer.ApiResponse statusResponse() {
        String appVer = "?";
        try {
            appVer = appContext.getPackageManager().getPackageInfo(appContext.getPackageName(), 0).versionName;
        } catch (Exception ignored) {}
        // pure-direct: chest/header 可用性改由直驱串口报告，不再经 binder。
        return HttpServer.ApiResponse.ok("{\"ok\":true,"
                + "\"appVersion\":\"" + appVer + "\","
                + "\"apiLevel\":" + android.os.Build.VERSION.SDK_INT + ","
                + "\"chestAvailable\":" + directChestReady() + ","
                + "\"headerAvailable\":" + directHeaderReady() + ","
                + "\"androidTtsReady\":" + ttsCenter.isReady() + "}");
    }

    // 無 reboot：App 是第三方 sideload，無 REBOOT 權限 (signature|system)，實機回
    // "Neither user 10020 nor current process has android.permission.REBOOT"，su
    // 亦在 app context 拿不到 (Permission denied)——UUID 卡改做手動重開機提示。

    // 面板 URL/顯示用本機 IP（updatePanelUrlDisplay/複製連結經這裡讀）。
    public String getWifiIp() {
        try {
            WifiManager wm = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            int ipInt = wm.getConnectionInfo().getIpAddress();
            String wifiIp = Formatter.formatIpAddress(ipInt);
            if (wifiIp != null && !wifiIp.equals("0.0.0.0") && !wifiIp.isEmpty()) {
                return wifiIp;
            }
            // 热点 AP 模式或未連接作 STA 時，WifiManager 回 0.0.0.0；改列舉網卡找 site-local
            try {
                java.util.Enumeration<java.net.NetworkInterface> en = java.net.NetworkInterface.getNetworkInterfaces();
                while (en != null && en.hasMoreElements()) {
                    java.net.NetworkInterface intf = en.nextElement();
                    java.util.Enumeration<java.net.InetAddress> addrs = intf.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        java.net.InetAddress addr = addrs.nextElement();
                        if (!addr.isLoopbackAddress() && addr instanceof java.net.Inet4Address) {
                            String host = addr.getHostAddress();
                            // 192.168/10./172.16/12 私網先算數；另見 isSiteLocal 註：fd00::/8
                            // IPv6 ULA 這部機用不着，不判）。
                            if (host != null && (host.startsWith("192.168.") || host.startsWith("10.")
                                    || isPrivate172(host))) {
                                return host;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
            return wifiIp != null ? wifiIp : "<device-ip>";
        } catch (Exception e) {
            return "<device-ip>";
        }
    }

    /** 172.16.0.0–172.31.255.255 私網段（RFC1918 172.16/12）。 */
    private static boolean isPrivate172(String host) {
        if (!host.startsWith("172.")) return false;
        int dot = host.indexOf('.', 4);
        if (dot < 0) return false;
        try {
            int second = Integer.parseInt(host.substring(4, dot));
            return second >= 16 && second <= 31;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}

