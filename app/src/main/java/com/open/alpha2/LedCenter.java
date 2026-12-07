package com.open.alpha2;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.util.Log;

import com.ubtechinc.alpha.hardware.DirectLedController;
import com.ubtechinc.alpha.hardware.HardwareDirectManager;
import com.ubtechinc.alpha.hardware.HardwareVersion;
import com.ubtechinc.alpha.hardware.MouthLedData;
import com.ubtechinc.alpha.jni.LedControl;

import java.util.Map;

/**
 * LED 層：5-mic 頭/眼、嘴部、底層 JNI/serial 除錯端點。
 */
public final class LedCenter {
    private static final String TAG = "LedCenter";

    private final Context appContext;
    private final Handler mainHandler;
    private final RingtoneCenter ringtoneCenter;

    public LedCenter(Context context, Handler mainHandler, RingtoneCenter ringtoneCenter) {
        this.appContext = context.getApplicationContext();
        this.mainHandler = mainHandler;
        this.ringtoneCenter = ringtoneCenter;
        registerVolumeChangeReceiver();
    }

    /** onDestroy 共用：停 pad LED worker＋meter worker＋反註冊音量廣播。 */
    public void shutdown() {
        padLedExecutor.shutdownNow();
        volumeMeterExecutor.shutdownNow();
        try {
            if (volumeChangeReceiver != null) {
                appContext.unregisterReceiver(volumeChangeReceiver);
            }
        } catch (Throwable ignore) {
        }
        volumeChangeReceiver = null;
    }

    // 任何路改系統音量（實體 V+/V-、HTML 音量 slider、Android 設定）都會出這個
    // 廣播——這裡聽住，條綠燈 bar 什麼路改都跟到，不必逐個 call 位勾。
    private BroadcastReceiver volumeChangeReceiver = null;

    private void registerVolumeChangeReceiver() {
        try {
            volumeChangeReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    try {
                        if (intent == null) return;
                        // 常數逐字寫：這個 SDK 沒有 AudioManager.EXTRA_VOLUME_STREAM_TYPE
                        int stream = intent.getIntExtra(
                                "android.media.EXTRA_VOLUME_STREAM_TYPE", -1);
                        if (stream != android.media.AudioManager.STREAM_MUSIC) return;
                        showVolumeMeter();
                        // 反向同步：什麼路改音量（HTML slider／頭頂 +/- 鍵／語音大小聲）
                        // 都會出這個 broadcast，順手 publish 個 volume_changed 上 WS，
                        // 等 HTML 兩邊 slider 即時跟回（正向 HTML→機械人是經
                        // /api/audio/volume/set 回包即時同步；見 app-log.js
                        // appendLog＋app-servo.js onVolumeChangedEvent）。
                        // 純讀 AudioManager＋組 string，無阻塞，onReceive 時限內搞定。
                        try {
                            android.media.AudioManager am = (android.media.AudioManager)
                                    appContext.getSystemService(Context.AUDIO_SERVICE);
                            if (am != null) {
                                int vol = am.getStreamVolume(
                                        android.media.AudioManager.STREAM_MUSIC);
                                int max = am.getStreamMaxVolume(
                                        android.media.AudioManager.STREAM_MUSIC);
                                EventBus.get().publish("volume_changed",
                                        "{\"volume\":" + vol + ",\"max\":" + max + "}");
                            }
                        } catch (Throwable ignore) {
                        }
                    } catch (Throwable ignore) {
                    }
                }
            };
            appContext.registerReceiver(volumeChangeReceiver,
                    new IntentFilter("android.media.VOLUME_CHANGED_ACTION"));
        } catch (Throwable t) {
            Log.w(TAG, "volume receiver register failed", t);
            volumeChangeReceiver = null;
        }
    }

    // -- Pad (+/-) 實體鍵指示燈 -----------------------------------------------
    // 真機掃描確認: ledSetOn(14) = volume- 燈, ledSetOn(16) = volume+ 燈。
    // firmware 不會自亮，按住期間由 app 連發補燈，放手補 OFF；
    // wifi 燈 (12/13) firmware 不會自己著，繼續手動（三態：關/紅/藍）。
    private static final int PAD_LED_INDEX_MINUS = 14;
    private static final int PAD_LED_INDEX_PLUS = 16;
    private static final long PAD_LED_INTERVAL_MS = 80;
    // alpha2services 已移除，無人再搶 /dev/led_eye，重試只防偶發打不開。
    private static final int PAD_LED_OPEN_ATTEMPTS = 3;
    private final java.util.concurrent.ExecutorService padLedExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    // 音量計專用單線程：不可以同上面 padLedExecutor 共用——pad worker 在按住
    // 期間 loop 不放（80ms 一轉），共用的時候 meter update 會排隊等到放手先動
    // （實機驗明：長按連減的時候頭綠燈不跟，放手先一次性變）。分開之後兩邊經
    // DirectLedController 全局鎖排先後，不會打架。
    private final java.util.concurrent.ExecutorService volumeMeterExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /** meter 更新專用 post（與 postPadLed 一樣吞 RejectedExecutionException）。 */
    public void postVolumeMeter(Runnable r) {
        try {
            volumeMeterExecutor.execute(r);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    /** onDestroy() 會 shutdownNow() 上面條 executor，但 wifi receiver
     *  之前 postDelayed 了的 runnable (1200ms) 還會在之後照開，當時再排就撞上
     *  RejectedExecutionException 崩潰在 main thread——app
     *  正在收皮當時掉了個 LED 更新是正確行為，吞了它。
     *  公開是因為 mute 鍵小智開關／mute LED 發送都借這條單線程做背景執行。 */
    public void postPadLed(Runnable r) {
        try {
            padLedExecutor.execute(r);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    private volatile boolean padMinusHeld = false;
    private volatile boolean padPlusHeld = false;
    private volatile boolean padLedWorkerRunning = false;
    // pad 實體鍵狀態世代：每次 setPad*Held 即 +1。GestureCenter 雙鍵總停後
    // 1.5s 的 failsafe 關燈，只是在世代沒有動過（期間沒有新按下按鈕）先清——不是會
    // 關了人們跟住按住那個燈（見 stopAllViaPads）。
    private final java.util.concurrent.atomic.AtomicInteger padHeldEpoch =
            new java.util.concurrent.atomic.AtomicInteger();

    /** 手勢層設定實體鍵狀態 (0x5a-0x5f)，跟著立即調 padLedUpdate()。 */
    public void setPadMinusHeld(boolean held) {
        padMinusHeld = held;
        padHeldEpoch.incrementAndGet();
    }

    public void setPadPlusHeld(boolean held) {
        padPlusHeld = held;
        padHeldEpoch.incrementAndGet();
    }

    /** 讀世代（failsafe 關燈用；見上）。 */
    public int getPadHeldEpoch() {
        return padHeldEpoch.get();
    }

    /**
     * V+/V- 綠色音量計（用戶要求）：讀 STREAM_MUSIC 即時音量，0-4 個綠燈
     * 顯示在頭（能用只有 1-4，見上面位圖）。level 0 即全滅，滿格即 4 個。
     * 每次按下按鈕即更，留下不還原（disco／LED 頁／下次按下按鈕會自然覆寫）。
     * 行 pad 單線程，與 pad 燈 burst 排隊，不會與 JNI 打架。
     */
    private static final int VOLUME_LED_GREEN = 2;
    private static final int VOLUME_LED_BRIGHTNESS = 9;

    public void showVolumeMeter() {
        postVolumeMeter(() -> {
            try {
                android.media.AudioManager am = (android.media.AudioManager)
                        appContext.getSystemService(Context.AUDIO_SERVICE);
                if (am == null) return;
                int level;
                int max;
                try {
                    level = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
                    max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
                } catch (Throwable t) {
                    return;
                }
                int count;
                if (level <= 0 || max <= 0) {
                    count = 0;
                } else {
                    count = Math.min(4, Math.max(1, (int) Math.round(level * 4.0 / max)));
                }
                int p4;
                int p3;
                switch (count) {
                    case 1: p4 = 1; p3 = 16; break;
                    case 2: p4 = 3; p3 = 24; break;
                    case 3: p4 = 7; p3 = 28; break;
                    case 4: p4 = 15; p3 = 30; break;
                    default: p4 = 0; p3 = 0; break;
                }
                DirectLedController.setHead5MicRaw(VOLUME_LED_GREEN, VOLUME_LED_BRIGHTNESS,
                        p3, p4, Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 0);
            } catch (Throwable ignore) {
            }
        });
    }

    /**
     * 按住 +/- firmware 不會自亮 14/16，所以按住期間繼續由
     * app 主動點亮；放手後補 ledSetOFF 清場。單線程 worker，正在跑不重入。
     */
    public synchronized void padLedUpdate() {
        // check-then-set 要原子——兩個線程與按的時候不要開多條 worker 打架。
        if (padLedWorkerRunning) {
            return;
        }
        padLedWorkerRunning = true;
        postPadLed(() -> {
            int lastCombo = -1; // bit0=minus bit1=plus；只在組合變化先補發（無人搶燈）
            try {
                for (;;) {
                    while (padMinusHeld || padPlusHeld) {
                        int combo = (padMinusHeld ? 1 : 0) | (padPlusHeld ? 2 : 0);
                        if (combo != lastCombo) {
                            // 轉組合（例如兩個按住放開一個）先全局關一次——
                            // 硬件無逐粒關，放開那個不清會著到全部放手。
                            if (lastCombo != -1 && !assertPadLedsOffBurst()) {
                                Log.w(TAG, "pad combo-change off-burst failed");
                            }
                            assertPadLedsComboBurst();
                            lastCombo = combo;
                        }
                        Thread.sleep(PAD_LED_INTERVAL_MS);
                    }
                    if (!assertPadLedsOffBurst()) {
                        Log.w(TAG, "pad release off-burst failed, pads may stay lit");
                    }
                    if (!padMinusHeld && !padPlusHeld) break;
                    // 關燈途中又按過：回到 loop，不交棒
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                padLedWorkerRunning = false;
            }
        });
    }

    /** 單一次突發內各次 open() 嘗試之間的間隔（毫秒）。 */
    private static final long PAD_LED_RETRY_GAP_MS = 40;

    /** pad LED open 重試間隔（combo／off／wifi 三個 burst loop 逐字一樣）。 */
    private static boolean sleepPadRetryGap() {
        try {
            Thread.sleep(PAD_LED_RETRY_GAP_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return true;
    }

    /**
     * 按住期間點亮組合 burst：open 到就按 padMinusHeld/padPlusHeld 點 14/16
     *（累加式，兩顆齊按兩顆都著），打不開就重試。
     */
    private boolean assertPadLedsComboBurst() {
        // 2-mic 沒有 /dev/led_eye，亦沒有 pad 燈；直接當成功，不要碰 JNI。
        if (HardwareVersion.is2Mic()) return true;
        for (int attempt = 1; attempt <= PAD_LED_OPEN_ATTEMPTS; attempt++) {
            final boolean[] openOk = {false};
            // open→ioctl→close 包入全局驅動鎖：/dev/led_eye 頂不順併發 open，
            // 與 disco 高頻打燈撞即有機會硬 hang。重試 sleep 留在鎖外面。
            DirectLedController.runExclusive(() -> {
                try {
                    openOk[0] = LedControl.open();
                } catch (Throwable t) {
                    Log.w(TAG, "pad LED open() threw", t);
                }
                if (openOk[0]) {
                    try {
                        if (padMinusHeld) {
                            LedControl.ledSetOn(PAD_LED_INDEX_MINUS);
                        }
                        if (padPlusHeld) {
                            LedControl.ledSetOn(PAD_LED_INDEX_PLUS);
                        }
                    } finally {
                        try {
                            LedControl.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
            if (openOk[0]) {
                if (attempt > 1) {
                    Log.d(TAG, "pad LED device opened on attempt " + attempt);
                }
                return true;
            }
            if (!sleepPadRetryGap()) return false;
        }
        Log.w(TAG, "pad LED open() failed " + PAD_LED_OPEN_ATTEMPTS
                + "x in a row (device busy?)");
        return false;
    }

    /**
     * 放手後關燈 burst：全域 OFF（ledSetOFF 是「一鑊清空」，頭/眼/pad/wifi/嘴
     * 全部死）之後立即補回應該留下的燈。
     *
     * 實機 logcat 捉到的原 bug：這裡以前只是打 OFF 再補個嘴，head/eye/pad/wifi
     * 就永久黑——實機是按一次 V+/V- 放開就見到整部機燈爆一鑊再只剩個嘴，
     * disco 跳舞途中被踩到就整段不見。wifi 尤其慘：applyWifiLedInternal 每隔
     * 幾百 ms 又補回 wifi 一次，於是 OFF→補 wifi 無限 ping-pong。
     *
     * 現在用 runBatch（OFF + 補燈同一個 open，中間零黑場），跟 ledPadSet 那套
     * 一致。keepPads=false：實體鍵放手就是那個(s)要滅，不應該照 mirror 補回。
     */
    private boolean assertPadLedsOffBurst() {
        // 2-mic 沒有 pad/wifi 燈；不要行全域 OFF，否則會誤關頭/眼燈。
        if (HardwareVersion.is2Mic()) return true;
        for (int attempt = 1; attempt <= PAD_LED_OPEN_ATTEMPTS; attempt++) {
            java.util.List<DirectLedController.LedOp> ops = new java.util.ArrayList<>(6);
            ops.add(DirectLedController.LedOp.off());
            // keepPads 看播歌指示燈：它著的時候，實體鍵放手不應該連它一起關。
            appendRestoreOps(ops, false, null);
            if (DirectLedController.runBatch(ops)) {
                // 全局關連 pad 試燈態一起清（硬件現實：兩個一起死，mirror 不呃人）。
                // 旗操作與 ledPadSet 握同一把鎖，不要兩邊同時改。
                synchronized (padToggleLock) {
                    padMinusLit = false;
                    padPlusLit = false;
                }
                return true;
            }
            if (!sleepPadRetryGap()) return false;
        }
        Log.w(TAG, "pad LED off: batch failed " + PAD_LED_OPEN_ATTEMPTS + "x in a row");
        return false;
    }

    /**
     * 全域 OFF 之後要補回的燈（頭 → 眼 → pad → wifi），一個接一個加落去。
     *
     * @param keepPads  false = 實體音量鍵放手，pad 兩個都不補（要它們關）。
     * @param wifiOverride null = 照 wifiLedState 補；"red"/"blue" = 補這隻新色；
     *                     "off" = 不補 wifi（ledWifiSet(color=off) 用）。
     * 頭/眼只在真是著過先補（DirectLedController.lastHeadParams 未打過會回 null）。
     *
     * pad/wifi 的 mirror 一定要握住 padToggleLock 讀：ledPadSet 同一個全域 OFF
     * 補燈都是在這把鎖裡面做。不鎖就會讀到半舊半新——實機見過連續轉 wifi 色
     * （每轉一次都全域 OFF 一次）撞埋 pad 試燈，補燈時 pad 旗未更新，
     * 那個 v-/v+ 就被 OFF 了又不補回，變成間中關。
     * 鎖是可重入，ledPadSetLocked 本身已握住，巢狀安全。
     */
    private void appendRestoreOps(java.util.List<DirectLedController.LedOp> ops,
                                  boolean keepPads, String wifiOverride) {
        int[] h = DirectLedController.lastHeadParams();
        if (h != null) {
            ops.add(DirectLedController.LedOp.head(h[0], h[1], h[2], h[3],
                    Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 0));
        }
        int[] e = DirectLedController.lastEyeParams();
        if (e != null) {
            ops.add(DirectLedController.LedOp.eye(e[0], e[1], e[2], e[3],
                    Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 0));
        }
        synchronized (padToggleLock) {
            if (keepPads) {
                if (padMinusLit) ops.add(DirectLedController.LedOp.on(PAD_LED_INDEX_MINUS));
                if (padPlusLit) ops.add(DirectLedController.LedOp.on(PAD_LED_INDEX_PLUS));
            }
            String w = wifiOverride != null ? wifiOverride : wifiLedState;
            if ("blue".equals(w)) {
                ops.add(DirectLedController.LedOp.on(WIFI_LED_INDEX_BLUE));
            } else if ("red".equals(w)) {
                ops.add(DirectLedController.LedOp.on(WIFI_LED_INDEX_RED));
            }
        }
    }

    /**
     * 節奏燈（disco）的系統燈：**跟頭/眼/嘴同一個 batch、同一個 disco job
     * 一起著一起關**，不要另外開一套狀態機（用戶要求）。
     *
     * 這裡**寫入** padMinusLit/padPlusLit（即是當成「按了個按鈕」），所以之後
     * 使用者手動改 pad 就真是改到、不會彈回——與 wifi/mute 一致。這個是修正
     * 之前 pad 的 API 講大話：`led/pad/set?on=false` 回 ok 但粒燈立即彈回
     * （實測 minus=false 送完立即 true）。disco 是「開燈那刻設一次」，
     * 不是整首歌鎖住使用者隻手。
     *
     * @param on true = 正在著：pad v-(14)/v+(16) + wifi 紅(13)。
     *            false = 關：pad 兩個都關，wifi 校回真實連線態。
     */
    public java.util.List<DirectLedController.LedOp> discoSystemLightsOps(boolean on) {
        java.util.List<DirectLedController.LedOp> ops = new java.util.ArrayList<>(5);
        if (on) {
            // 只加不減：pad 由關變著與 wifi 轉紅都是累加式，不必全域 OFF。
            padMinusLit = true;
            padPlusLit = true;
            ops.add(DirectLedController.LedOp.on(PAD_LED_INDEX_MINUS));
            ops.add(DirectLedController.LedOp.on(PAD_LED_INDEX_PLUS));
            ops.add(DirectLedController.LedOp.on(WIFI_LED_INDEX_RED));
            wifiLedState = "red";
        } else {
            // 關：pad 不補（跟 disco 一起關）；wifi 校回真實連線態（通了就藍）。
            padMinusLit = false;
            padPlusLit = false;
            appendRestoreOps(ops, false, realWifiColor());
            String real = realWifiColor();
            wifiLedState = real;
        }
        return ops;
    }

    /** 現查 wifi 開關制＋連線態，出 "blue"/"red"/"off"。 */
    private String realWifiColor() {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    appContext.getSystemService(Context.WIFI_SERVICE);
            if (wm == null || !wm.isWifiEnabled()) return "off";
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "red";
            android.net.NetworkInfo ni =
                    cm.getNetworkInfo(android.net.ConnectivityManager.TYPE_WIFI);
            return (ni != null && ni.isConnected()) ? "blue" : "red";
        } catch (Throwable t) {
            return "blue";
        }
    }

    // -- WiFi 燈 (12 藍=有網 / 13 紅=無網) --------------------------------------
    private static final int WIFI_LED_INDEX_BLUE = 12;
    private static final int WIFI_LED_INDEX_RED = 13;
    private BroadcastReceiver wifiLedReceiver;
    private Runnable wifiLedReapply;

    public void registerWifiLedReceiver() {
        // 重入保護：不要 register 兩次漏掉第一個 receiver。
        if (wifiLedReceiver != null) return;
        wifiLedReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent != null ? intent.getAction() : "";
                // 收斂：關閉 wifi 時 DISABLED 與 disconnected 兩個 broadcast 先後不定，
                // 先到的若判了紅，後到的關燈蓋過；反之亦然。1.2s 後按權威狀態重設一次，
                // 保證最終一致（單線程 executor 保序，debounce 防堆積）。
                if (wifiLedReapply != null) mainHandler.removeCallbacks(wifiLedReapply);
                wifiLedReapply = new Runnable() {
                    @Override public void run() { applyWifiLed(); }
                };
                mainHandler.postDelayed(wifiLedReapply, 1200);
                if (WifiManager.WIFI_STATE_CHANGED_ACTION.equals(action)) {
                    // 開關本身：關了即關燈；其他狀態轉 query 最新為準。
                    int st = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1);
                    if (st == WifiManager.WIFI_STATE_DISABLED
                            || st == WifiManager.WIFI_STATE_DISABLING) {
                        applyWifiLedState(false, false);
                    } else {
                        applyWifiLed();
                    }
                    return;
                }
                // 連線變化：intent 自帶的 NetworkInfo 即權威新狀態，直接用，
                // 不重查（重查有 race：broadcast 到了但 ConnectivityManager
                // 還是舊值，會凍結在紅燈，實機見過）。但開關制要現查——關閉 wifi
                // 時 DISABLED 與 disconnected 兩個 broadcast 先後到，後者若
                // 當 wifi 還開著就會重新點亮紅燈蓋過關燈。
                android.net.NetworkInfo info = intent != null ? intent
                        .getParcelableExtra(WifiManager.EXTRA_NETWORK_INFO) : null;
                if (info != null && info.getType()
                        == android.net.ConnectivityManager.TYPE_WIFI) {
                    boolean onNow = isWifiEnabledNow();
                    applyWifiLedState(onNow, onNow && info.isConnected());
                } else {
                    applyWifiLed();
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        appContext.registerReceiver(wifiLedReceiver, filter);

        // App 啟動時按當前狀態立即設好。
        applyWifiLed();
    }

    public void unregisterWifiLedReceiver() {
        if (wifiLedReapply != null) {
            mainHandler.removeCallbacks(wifiLedReapply);
            wifiLedReapply = null;
        }
        if (wifiLedReceiver != null) {
            try {
                appContext.unregisterReceiver(wifiLedReceiver);
            } catch (IllegalArgumentException ignored) {
                // 已經不在這裡（被系統／重複 unregister）
            } finally {
                // 一定要清：否則 registerWifiLedReceiver() 的重入保護會永遠 early-return，
                // WiFi 燈再沒有 receiver 可以重新註冊。
                wifiLedReceiver = null;
            }
        }
    }

    /** WiFi 燈狀態切換入口（已知名確狀態版） - 排給 pad LED 單線程 executor 執行。 */
    private void applyWifiLedState(final boolean wifiOn, final boolean connected) {
        postPadLed(() -> applyWifiLedInternal(wifiOn, connected));
    }

    /** 現查 wifi 開關制（裹 try/catch，查不到當開著，由連線態決定）。 */
    private boolean isWifiEnabledNow() {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    appContext.getSystemService(Context.WIFI_SERVICE);
            return wm == null || wm.isWifiEnabled();
        } catch (Exception e) {
            Log.w(TAG, "wifi enabled check failed", e);
            return true;
        }
    }

    /** WiFi 燈狀態切換入口（現查版：開機/開關變化時用） - 排給 pad LED 單線程 executor 執行。 */
    private void applyWifiLed() {
        postPadLed(() -> applyWifiLedSync());
    }

    /** 上面的同步本體——ledPadSet 獨立關的時候要立即同一步做埋，不經 executor
     *  排隊（否則與補燈搶鎖次序亂）。 */
    private void applyWifiLedSync() {
        final boolean wifiOn;
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    appContext.getSystemService(Context.WIFI_SERVICE);
            wifiOn = wm != null && wm.isWifiEnabled();
        } catch (Exception e) {
            Log.w(TAG, "wifi enabled check failed", e);
            return;
        }
        boolean conn = false;
        if (wifiOn) {
            try {
                android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                        appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    android.net.NetworkInfo ni =
                            cm.getNetworkInfo(android.net.ConnectivityManager.TYPE_WIFI);
                    conn = ni != null && ni.isConnected();
                }
            } catch (Exception e) {
                Log.w(TAG, "wifi connected check failed", e);
            }
        }
        applyWifiLedInternal(wifiOn, conn);
    }

    /** Wi-Fi 燈試燈＋mirror 用的最後態（red/blue/off）。applyWifiLedInternal
     *  與 ledWifiSet 都會更新；LED tab 頭燈第 5 個跟這個畫（硬件就是這樣）。 */
    private volatile String wifiLedState = "off";

    /**
     * 實際切換：只在目標顏色同上次不同先打硬件（見下面注釋）。紅↔藍只是點 ledSetOn(12/13)，
     * wifi 關閉先做全域 OFF；都是 burst 重試式。
     */
    private void applyWifiLedInternal(boolean wifiOn, boolean connected) {
        String want = !wifiOn ? "off" : (connected ? "blue" : "red");
        // 沒有變色就一個 ioctl 都不必打。實機 logcat 見過舊 path 隔幾百 ms 就
        // 「全域 OFF → sleep 100ms → 只剩個 wifi」這樣 ping-pong，還要整部機
        // 黑 100ms，disco 頭/眼跳舞被踩到就整段不見。加這個閘之後全部靜。
        synchronized (padToggleLock) {
            if (want.equals(wifiLedState)) return;
            if (!wifiOn) {
                // 關＝全域 OFF（會連頭/眼一起清）。跟回原本語義。
                if (assertPadLedsOffBurst()) wifiLedState = "off";
                return;
            }
            // 紅↔藍只是打 ledSetOn(12/13)，不必先 OFF（見 ledWifiSet 註解）。
            if (assertSingleLedBurst(connected ? WIFI_LED_INDEX_BLUE : WIFI_LED_INDEX_RED)) {
                wifiLedState = want;
            }
        }
    }

    /** 一次突發：重試 open()/dev/led_eye 直到開啟為止，點亮單一個 LED 索引。
     *  open→ioctl→close 入全局驅動鎖，不要與 disco 撞 open（見上）。 */
    private boolean assertSingleLedBurst(int index) {
        // 2-mic 沒有 wifi/pad 燈（ledSetOn 無效）；no-op 成功。
        if (HardwareVersion.is2Mic()) return true;
        for (int attempt = 1; attempt <= PAD_LED_OPEN_ATTEMPTS; attempt++) {
            final boolean[] openOk = {false};
            DirectLedController.runExclusive(() -> {
                try {
                    openOk[0] = LedControl.open();
                } catch (Throwable t) {
                    Log.w(TAG, "wifi LED open() threw", t);
                }
                if (openOk[0]) {
                    try {
                        LedControl.ledSetOn(index);
                    } finally {
                        try {
                            LedControl.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
            if (openOk[0]) {
                return true;
            }
            if (!sleepPadRetryGap()) return false;
        }
        Log.w(TAG, "wifi LED open() failed " + PAD_LED_OPEN_ATTEMPTS + "x in a row");
        return false;
    }

    // -- Alpha2 PIR 警示反應 (LED+鈴聲) ----------------------------------------------
    // 監聽獨立的 "alpha2_pir_state" event, 用 Alpha2 backend
    // 的 LED API 觸發 LED/鈴聲。
    //
    // PIR raw 事件 (chest cmd=-109, "PIR HUMON DETECT") 會正常觸發 -
    // 這台機器底層 chest MCU 硬體本身能做 PIR。
    //
    // LED 部分: 眼/頭 5-mic LED 長亮紅燈 (setHeadEyeLedLong(1, 9)), 顏色代碼 1=紅,
    // 見下面 LEDs 一節 color 表 (1=紅 2=綠 3=藍 4=黃 5=紫 6=青 7=白)。
    //
    // 這台機器頭板的 5-mic head/eye LED
    // 對 PIR 警示反應是有效的 (眼/頭會亮紅燈)。PIR 警示只
    // 走這一條路, 沒有再加 mouth LED breathing 做 fallback, 嘴部不用閃, 和鈴聲一起
    // 僅眼/頭長亮紅燈。
    private volatile boolean alpha2PirAlertActive = false;
    // 獨立於 pir/set 感應器硬件開關本身 - 預設關, 使用者要自己選開才會有 LED/聲反應,
    // 避免一開機就無閃紅燈/響鈴。
    private volatile boolean alpha2PirAlertEnabled = false;
    // PIR 硬件開關自記態（胸口讀不回，只能記最後一次設定；預設關——
    // 使用者要自己開先有事件；開機 SonarCenter 會主動送一次關，
    // 就算硬件留住上次開的態都跟回「預設關」）。
    private volatile boolean pirEnabled = false;

    /** 由 pir/alert_enabled endpoint (pirAlertEnabledResponse) 轉調。 */
    public void setPirAlertEnabled(boolean enabled) {
        alpha2PirAlertEnabled = enabled;
        if (!enabled && alpha2PirAlertActive) {
            // 中途關掉開關也要立即關掉目前亮著的燈/停止正在播的聲音, 不只是不再對之後的
            // 事件有反應。
            new Thread(new Runnable() {
                @Override
                public void run() {
                    applyAlpha2PirLedAndSound(false);
                }
            }).start();
        }
    }

    public synchronized void applyAlpha2PirLedAndSound(boolean triggered) {
        if (!alpha2PirAlertEnabled && triggered) {
            return; // 開關關閉 - 不理會新觸發 (但已經亮著的仍然可以經由
                     // setPirAlertEnabled(false) 關掉)。
        }
        if (triggered == alpha2PirAlertActive) {
            return; // 避免每次重複收到同一個狀態的事件都重新送一次 LED/聲音, 和
                     // onSonarDistanceReceived() 一致的做法。
        }
        alpha2PirAlertActive = triggered;
        // PIR 警示（獨立網頁「PIR 測試」開關 alpha2PirAlertEnabled 控制）直接單發
        // setHeadEyeLedLong()/stop——後到者胜，無需取消任何東西。
        try {
            if (triggered) {
                setHeadEyeLedLong(1, 9); // 1 = 紅 (red), 9 = 最光
            } else {
                DirectLedController.stopHead5Mic();
                DirectLedController.stopEye5Mic();
            }
        } catch (Throwable t) {
            // 5-mic head/eye LED 路徑失敗時記 warning（PIR 警示只走這條路，不加 mouth fallback）。
            Log.w(TAG, "applyAlpha2PirLedAndSound: 5-mic head/eye LED path failed", t);
        }
        if (triggered) {
            ringtoneCenter.playPirAlertCue(); // lazy-lookup 好的 "Heaven" 鈴聲
        } else {
            ringtoneCenter.stopRingtonePlayback();
        }
    }

    // -- PIR 事件接線 --
    public void registerAlpha2PirAlertListener() {
        EventBus.get().subscribe(new EventBus.Listener() {
            @Override
            public void onEvent(String line) {
                if (!line.contains("\"type\":\"alpha2_pir_state\"")) {
                    return;
                }
                final Boolean triggered = extractPirTriggered(line);
                if (triggered == null) {
                    return;
                }
                // onEvent() 在 main thread 執行 - AIDL/JNI LED call 搬到 background
                // thread, 不要用主執行緒, 和專案一貫做法一致 (見
                // registerPirAlertListener()/registerChestMuteKeyTestListener())。
                // 一事件一條新 thread 會令連續的 true/false 事件亂序（後發才→燈卡紅＋警示狀態
                // 與硬件不一致）；排去單線程 pad executor 保序。
                postPadLed(new Runnable() {
                    @Override
                    public void run() {
                        applyAlpha2PirLedAndSound(triggered);
                    }
                });
            }
        });
    }

    /** 從 EventBus 發布的「pir_state」JSON 行中取出「triggered」後面的布林值
     * （不使用 JSON 函式庫的寫法，與本專案其餘部分一致）。 */
    private static Boolean extractPirTriggered(String line) {
        String key = "\"triggered\":";
        int i = line.indexOf(key);
        if (i < 0) return null;
        int start = i + key.length();
        if (line.startsWith("true", start)) return true;
        if (line.startsWith("false", start)) return false;
        return null;
    }

    // directChestReady() 薄 delegate（實現見 DirectProbes，與下面 headerReady() 一對）。
    private boolean directChestReady() {
        return DirectProbes.isChestReady(appContext);
    }

    // 真機已確認 cmd=72 開關生效, PIR 觸發正常。
    public HttpServer.ApiResponse pirSetResponse(Map<String, String> query) {
        boolean enabled = ApiValidator.requireBoolean(query, "on");
        boolean sent = HardwareDirectManager.get(appContext).chest().setPirEnabled(enabled);
        if (sent) pirEnabled = enabled;
        return MainActivity.sentReadyResponse(sent, directChestReady());
    }

    /** 面板入頁同步共用：讀 PIR 自記態（硬件讀不回；pir/set 顯式寫即同步）。 */
    public boolean isPirEnabled() {
        return pirEnabled;
    }

    /** 面板入頁同步共用：讀警示反應開關。 */
    public boolean isPirAlertEnabled() {
        return alpha2PirAlertEnabled;
    }

    /** pir/get 本體：硬件開關自記態＋警示反應開關一次性回，免面板開兩次口。 */
    public HttpServer.ApiResponse pirGetResponse() {
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"enabled\":" + isPirEnabled()
                + ",\"alertEnabled\":" + isPirAlertEnabled() + "}");
    }

    /** 映射共用：PIR 硬件單鍵 toggle（讀自記態，見 pirEnabled）。
     *  回 true＝已送達（taken 照實）；送不出即態不變。 */
    public synchronized boolean togglePir() {
        boolean next = !pirEnabled;
        boolean sent = false;
        try {
            sent = HardwareDirectManager.get(appContext).chest().setPirEnabled(next);
        } catch (Throwable t) {
            sent = false;
        }
        if (sent) pirEnabled = next;
        return sent;
    }

    /** 獨立於 pir/set 這個感應器硬件開關本身, 純粹控制
     *  「偵測到人就閃紅燈/響鈴」這個警示反應要不要開。已確認 PIR 事件
     *  本身 (cmd=-109, "PIR HUMON DETECT") 會正常觸發 - 這個
     *  endpoint 就是讓前端選擇要不要對這個事件有反應。 */
    public HttpServer.ApiResponse pirAlertEnabledResponse(Map<String, String> query) {
        boolean enabled = ApiValidator.requireBoolean(query, "on");
        setPirAlertEnabled(enabled);
        return HttpServer.ApiResponse.okTrue();
    }

    /** 與 led/head/set 及 led/eye/set 的 preset=long 相同的「long」（恆亮、常
     * 開）LED 效果，但可直接在伺服器端呼叫，無需 HTTP 往返。
     *  pure-direct 下單發即穩住。 */
    public void setHeadEyeLedLong(int color, int brightness) {
        DirectLedController.setHead5MicRaw(color, brightness, 31, 31, Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 0);
        DirectLedController.setEye5MicRaw(color, brightness, 255, 255, Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 0);
    }

    /** 這台機器 (head board / firmware 1.1.1.14) 的 obstacle LED 指示：
     *  頭/眼經 DirectLedController（pure-direct JNI，與 LED tab／disco 同一路，
     *  實機識著）長亮紫燈，同時閃嘴燈做多重提示。兩條路獨立 try/catch，
     *  其中一條失敗不會擋住另一條。 */
    public void applyObstacleIndicator(boolean triggered) {
        try {
            if (triggered) {
                setHeadEyeLedLong(5, 9); // 5 = 紫 (purple), see led/head/set color-code comment
            } else {
                DirectLedController.stopHead5Mic();
                DirectLedController.stopEye5Mic();
            }
        } catch (Throwable t) {
            Log.w(TAG, "applyObstacleIndicator: 5-mic head/eye LED path failed (known unsupported on this head board, see MouthLedData javadoc)", t);
        }
        try {
            if (triggered) {
                MouthLedData.breathing(150).apply(); // 快速呼吸 = 障礙物接近提示
            } else {
                MouthLedData.off().apply();
            }
        } catch (Throwable t) {
            Log.w(TAG, "applyObstacleIndicator: mouth LED fallback failed", t);
        }
    }

    private boolean headerReady() {
        return DirectProbes.isHeadReady(appContext);
    }

    // TTS 語音期間自動觸發的嘴部 LED 呼吸效果所用速度
    // (see startMouthLedForTts()/stopMouthLedForTts()) - 0 = 最快呼吸（實機確認有光），
    // 與 LED tab 條 slider 無關（那條 100-1000、預設 150，只管手動 led/mouth/set）。
    private static final int TTS_MOUTH_LED_SPEED = 0;

    /**
     * 在一段 TTS 語音期間啟動嘴部 LED 呼吸效果。在語音開始之後立即呼叫（機器
     * 人端的 speech_startTTS 與 Android 系統 TTS 兩者皆然），並與該語音實際
     * 結束時呼叫的 stopMouthLedForTts() 配對（機器人 TTS 為 onServerPlayEnd；
     * Android TTS 為 UtteranceProgressListener.onDone/onError——見
     * MainActivity.onCreate 中的 androidTts 設定）。
     *
     * 請注意，這無法事先依語音的實際長度計時：speech_startTTS 與 Android
     * TextToSpeech.speak() 都不會在音訊產生之前／期間回報其長度（機器人的
     * TTS 引擎在內部合成並播放；長度取決於呼叫端無法控制的合成過程），因此
     * 「讓嘴巴閃爍恰好 N 秒」是以括住實際語音再釋放的方式實作，而不是預先計
     * 算的固定長度——MouthLedData.breathing() 會持續運行（playDurationMs=MAX），
     * 直到對應的停止呼叫從任何一個完成訊號傳來。
     */
    public static void startMouthLedForTts() {
        mouthTtsActive = true;
        MouthLedData.breathing(TTS_MOUTH_LED_SPEED).apply();
    }

    public static void stopMouthLedForTts() {
        mouthTtsActive = false;
        MouthLedData.off().apply();
    }

    /** TTS 正在播不正在播（嘴是否它的）——disco 推嘴之前要讓路，不要與它打架。 */
    private static volatile boolean mouthTtsActive = false;

    public static boolean isMouthTtsActive() {
        return mouthTtsActive;
    }

    /** 頭燈 preset → {p5, p6, p8}。HTTP（led/head/set）與 MCP（led_set_head）共用，免兩處
     *  各抄一份對照表。speed<0＝經典值；speed 單位 ms（50-500）。 */
    private static int[] headPresetParams(String preset, int speed) {
        switch (preset) {
            case "flash":   return new int[]{speed < 0 ? 100 : speed, speed < 0 ? 100 : speed, 0};
            case "breathe": return new int[]{speed < 0 ? 5 : Math.max(1, speed / 20), speed < 0 ? 20 : speed / 5, 1};
            case "chase":   return new int[]{speed < 0 ? 100 : speed, 0, 3};
            case "dual":    return new int[]{speed < 0 ? 500 : speed, 0, 5};
            case "long":
            default:        return new int[]{Integer.MAX_VALUE, 0, 0};
        }
    }

    /** 眼燈 preset → {p5, p6, p8}（眼無 breathe；mode 碼與頭不同，見 Alpha2RobotApi javadoc）。 */
    private static int[] eyePresetParams(String preset, int speed) {
        switch (preset) {
            case "flash": return new int[]{speed < 0 ? 100 : speed, speed < 0 ? 100 : speed, 0};
            case "chase": return new int[]{speed < 0 ? 100 : speed, 0, 1};
            case "dual":  return new int[]{speed < 0 ? 500 : speed, 0, 3};
            case "long":
            default:      return new int[]{Integer.MAX_VALUE, 0, 0};
        }
    }

    // -- LED（僅限 5 麥克風硬體路徑——伺服器端預設對應）--------------
    // 顏色／亮度／模式值已在真實 5 麥克風硬體上經使用者確認：
    //   color: 1=紅 2=綠 3=藍 4=黃 5=紫 6=青 7=白
    //   brightness: 1 (dimmest) .. 9 (brightest)
    //   preset -> (p5 upTime, p6 downTime, p7 runTime, p8 mode) mapping below.
    //   頭部與眼睛的模式代碼不同——參見 Alpha2RobotApi 的 javadoc。
    // 頭部左右各 5 個 LED 位置圖（實機試位確認）：
    //   P4＝左邊（正序）：滅=0，開1=1，開2=2，開3=4，開4=8，開5=16；
    //     開1,2=3，開1,2,3=7，開1,2,3,4=15，全開=31。
    //   P3＝右邊（反序）：滅=0，開1=16，開2=8，開3=4，開4=2，開5=1；
    //     開1,2=24，開1,2,3=28，開1,2,3,4=30，全開=31。
    //   注意：左右第 5 個給 wifi 搶走了（關不到），實際能用只有 1-4：
    //     左＝P4=15，右＝P3=30（disco 就是用這組）。
    //   V+/V- 綠色音量計（用戶要求）：最大聲 4 個綠燈、無聲全滅，
    //   見下面 showVolumeMeter()，GestureCenter 每次調音量都更一次。
    public HttpServer.ApiResponse ledHeadSet(Map<String, String> query) {
        // pure-direct: 5-mic 經 libhead_led.so JNI 直驅（DirectLedController），不再經 binder。
        String preset = ApiValidator.requireLedHeadPreset(query);
        if ("stop".equals(preset)) {
            boolean stopped = DirectLedController.stopHead5Mic();
            return MainActivity.sentReadyResponse(stopped, headerReady());
        }
        int color = ApiValidator.requireColor(query);
        int brightness = ApiValidator.requireBrightness(query);
        // 速度（ms，50-500）：flash p5/p6、chase/dual p5、breathe 按比例；
        // 不帶＝沿用各 preset 經典值（Blockly／舊客無影響）。
        int speed = ApiValidator.optionalIntRange(query, "speed", 50, 500, -1);
        int[] pp = headPresetParams(preset, speed);
        int p5 = pp[0], p6 = pp[1], p8 = pp[2];
        // 逐粒試燈：preset 跟住現在正在著的 mask（不帶＝全開，兼容舊客/Blockly）。
        int p3 = ApiValidator.optionalIntRange(query, "p3", 0, 31, 31);
        int p4 = ApiValidator.optionalIntRange(query, "p4", 0, 31, 31);
        boolean sent = DirectLedController.setHead5MicRaw(color, brightness, p3, p4, p5, p6, Integer.MAX_VALUE, p8);
        return MainActivity.sentReadyResponse(sent, headerReady());
    }

    public HttpServer.ApiResponse ledEyeSet(Map<String, String> query) {
        String preset = ApiValidator.requireLedEyePreset(query);
        if ("stop".equals(preset)) {
            boolean stopped = DirectLedController.stopEye5Mic();
            return MainActivity.sentReadyResponse(stopped, headerReady());
        }
        int color = ApiValidator.requireColor(query);
        int brightness = ApiValidator.requireBrightness(query);
        // 速度（ms，50-500）：flash p5/p6、chase/dual p5；不帶＝經典值。
        int speed = ApiValidator.optionalIntRange(query, "speed", 50, 500, -1);
        int[] pp = eyePresetParams(preset, speed);
        int p5 = pp[0], p6 = pp[1], p8 = pp[2];
        // 逐粒試燈：preset 跟住現在正在著的 mask（不帶＝全開，兼容舊客/Blockly）。
        int p3 = ApiValidator.optionalIntRange(query, "p3", 0, 255, 255);
        int p4 = ApiValidator.optionalIntRange(query, "p4", 0, 255, 255);
        boolean sent = DirectLedController.setEye5MicRaw(color, brightness, p3, p4, p5, p6, Integer.MAX_VALUE, p8);
        return MainActivity.sentReadyResponse(sent, headerReady());
    }

    // 眼部每邊 8 個 LED 位置圖（實機試位確認）：P3＝左眼，P4＝右眼；
    // 順時針排：12點=1號，3點=3號，6點=5號，9點=7號。
    // bit 對位：開1=16，開2=8，開3=4，開4=2，開5=1，開6=128，開7=64，開8=32；
    //   開1,2=24，開1,2,3=28，開1-4=30，開1-5=31，
    //   開1-6=159，開1-7=223，全開=255。
    // 平時 255/255 全開。

    /** 逐粒試燈用：直接寫 p3/p4 mask（長開 MAX，與 long preset 與形）。
     *  頭：P4＝左 5 個（正序 bit 1,2,4,8,16），P3＝右 5 個（反序 16,8,4,2,1）；
     *  第 5 個是 wifi 位（關不實），見上面位置圖。 */
    public HttpServer.ApiResponse ledHeadRaw(Map<String, String> query) {
        int color = ApiValidator.requireColor(query);
        int brightness = ApiValidator.requireBrightness(query);
        int p3 = ApiValidator.requireIntRange(query, "p3", 0, 31);
        int p4 = ApiValidator.requireIntRange(query, "p4", 0, 31);
        boolean sent = DirectLedController.setHead5MicRaw(color, brightness, p3, p4,
                Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 0);
        return MainActivity.sentReadyResponse(sent, headerReady());
    }

    /** 逐粒試燈用：直接寫 p3/p4 mask（長開 MAX）。眼：P3＝左眼，P4＝右眼，
     *  每邊 8 個 ring（bit 見上面位置圖，全開＝255）。 */
    public HttpServer.ApiResponse ledEyeRaw(Map<String, String> query) {
        int color = ApiValidator.requireColor(query);
        int brightness = ApiValidator.requireBrightness(query);
        int p3 = ApiValidator.requireIntRange(query, "p3", 0, 255);
        int p4 = ApiValidator.requireIntRange(query, "p4", 0, 255);
        boolean sent = DirectLedController.setEye5MicRaw(color, brightness, p3, p4,
                Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 0);
        return MainActivity.sentReadyResponse(sent, headerReady());
    }

    /** 逐粒試燈 mirror 用：回 DirectLedController 記下的最後燈態（硬件 write-only
     *  讀不回）。未打過＝-1，關了＝0。 */
    public HttpServer.ApiResponse ledStateGet() {
        String s = DirectLedController.lastStateJson();
        // 搭埋 pad 試燈態＋wifi 燈態：
        // s 尾是 ...}}，strip 走最尾個 outer }，攝 "pad" 與 "wifi" 入去，
        // 最尾補回一個 }（不是兩個！多一個 JSON 即爛，之前就是這樣瀨東西）。
        // 防呆：s 空/太短/不是 } 收尾（上游改格式的時候）即回原字串，不要掟
        // StringIndexOutOfBoundsException 變 500。
        if (s == null || s.length() < 2 || s.charAt(s.length() - 1) != '}') {
            return HttpServer.ApiResponse.ok(s == null ? "{\"ok\":false}" : s);
        }
        String extra = ",\"pad\":{\"minus\":" + padMinusLit
                + ",\"plus\":" + padPlusLit + "}"
                + ",\"wifi\":\"" + wifiLedState + "\"}";
        // 胸口 mute 燈有效態（小智連線 OR 播歌指示）：LED tab 靜音按鈕跟實機轉色用。
        // 未注入查詢即報 false（不要擋住整個 state）。
        boolean muteLit = false;
        try {
            MuteStateQuery q = muteStateQuery;
            if (q != null) muteLit = q.isMuteLit();
        } catch (Throwable ignore) {
            muteLit = false;
        }
        extra = extra.substring(0, extra.length() - 1) + ",\"mute\":" + muteLit + "}";
        return HttpServer.ApiResponse.ok(s.substring(0, s.length() - 1) + extra);
    }

    // -- 系統燈試燈（wifi／pad／mute）------------------------------------------
    // wifi 燈 firmware 不會自己著，由 applyWifiLedInternal 按連線態手動
    // （紅 13／藍 12）；這裡手動逼紅／藍／關——下次 wifi 狀態變的時候自動
    // 校回正，試燈用途 fire-and-forget（與 preset 按鈕一樣）。
    public HttpServer.ApiResponse ledWifiSet(Map<String, String> query) {
        String color = ApiValidator.requireWifiLedColor(query);
        boolean ok;
        if ("off".equals(color)) {
            // 關＝全局 OFF（會連頭/眼一起清，與 applyWifiLedInternal 同一語義）。
            ok = assertPadLedsOffBurst();
            if (ok) wifiLedState = "off";
        } else {
            // 紅↔藍只是打一個 ledSetOn(12/13) 就得，不必先全域 OFF——實機
            // 確認 ledSetOn 自己會換走上一隻色。（2026-09 試過改用
            // 「OFF + 補頭/眼/pad + 點新色」個 batch，結果每轉一次色就成版
            // 燈爆一鑊，v-/v+ 隔住就見到關，user 投訴。不要行那條路。）
            ok = assertSingleLedBurst("blue".equals(color) ? WIFI_LED_INDEX_BLUE : WIFI_LED_INDEX_RED);
            if (ok) wifiLedState = color;
        }
        return HttpServer.ApiResponse.okBool(ok);
    }

    /** 音量 -/+ pad 燈（ledSetOn 14／16）試燈：按一下開，再按一下關。
     *  硬件無逐粒關——關的時候全局 OFF 之後逐樣補回（另一個 pad → wifi →
     *  頭 → 眼，long 形），肉眼看只是這個關。disco 正在行的時候下一個 push
     *  （≤50ms）自然覆寫；LED tab 動畫 preset 會變長開（要閃回按多次）。
     *  on 不帶＝toggle。實體鍵按住的時候 worker 會搶（放手全局關，
     *  mirror 照清，見 assertPadLedsOffBurst）。 */
    private volatile boolean padMinusLit = false;
    private volatile boolean padPlusLit = false;

    /** 胸口 mute 燈的控制權在 XiaozhiBridge（小智連線態）。這裡只是一個
     *  callback：節奏燈與「已連線」燈共用一盞實體燈，所以只是報「這次是
     *  因為節奏燈而定/不定」，真正點哪個色由那邊 OR 埋小智狀態。 */
    public interface MuteLedSink {
        void applyMuteLed(boolean litByDisco);
    }

    private volatile MuteLedSink muteLedSink = null;

    public void setMuteLedSink(MuteLedSink s) {
        this.muteLedSink = s;
    }

    /** 節奏燈一起著埋胸口 mute 燈／一起關。跟 disco job 同一個時機叫，
     *  不是另外一套狀態機。 */
    public void discoMuteLed(boolean litByDisco) {
        MuteLedSink s = muteLedSink;
        if (s == null) return;
        try {
            s.applyMuteLed(litByDisco);
        } catch (Throwable t) {
            Log.w(TAG, "disco mute led failed", t);
        }
    }

    /** 胸口 mute 燈有效態查詢（小智 OR 播歌，見 XiaozhiBridge.isMuteLedLit）——
     *  供 led/state/get mirror 跟實機轉色用（未注入即報 false，不要擋住整個 state）。 */
    public interface MuteStateQuery {
        boolean isMuteLit();
    }

    private volatile MuteStateQuery muteStateQuery = null;

    public void setMuteStateQuery(MuteStateQuery q) {
        this.muteStateQuery = q;
    }
    // pad toggle 讀改寫鎖：連按快的時候兩個 request 會同時讀到同一個舊旗，
    // 一起著，結果應該關變著（之前「時得時不得」就是這樣來的）。成個 toggle
    // 握住把鎖做（連驅動 ops），排隊慢慢來，一次一個。
    private final Object padToggleLock = new Object();

    public HttpServer.ApiResponse ledPadSet(Map<String, String> query) {
        synchronized (padToggleLock) {
            return ledPadSetLocked(query);
        }
    }

    private HttpServer.ApiResponse ledPadSetLocked(Map<String, String> query) {
        String key = ApiValidator.requirePadKey(query);
        boolean minus = "minus".equals(key);
        String onStr = query.get("on");
        boolean on = (onStr == null || onStr.isEmpty())
                ? !(minus ? padMinusLit : padPlusLit)
                : ApiValidator.requireBoolean(query, "on");
        boolean ok;
        if (on) {
            ok = assertSingleLedBurst(minus ? PAD_LED_INDEX_MINUS : PAD_LED_INDEX_PLUS);
            if (ok) {
                if (minus) padMinusLit = true; else padPlusLit = true;
            }
        } else {
            // 關哪粒就留回另一個：OFF 是「一鑊清空」，所以要補回。
            // 補幾個用「實際應否著」（手動 OR 播歌指示燈）去判。
            // 注意：手動旗只可以改「今次按那個」，不可以順手把對面粒的手動旗
            // 覆寫成有效值——這樣會污染手動狀態（之前搞到歌停了之後，另一個
            // pad 永遠關不到）。對面粒原狀照留，appendRestoreOps 自然識補。
            if (minus) padMinusLit = false; else padPlusLit = false;
            // 一批過：OFF → 頭 → 眼 → 保留的 pad → wifi，一次 open，
            // 中間零停頓——逐個打要幾百 ms，肉眼見到整組閃一閃。
            java.util.List<DirectLedController.LedOp> ops = new java.util.ArrayList<>(6);
            ops.add(DirectLedController.LedOp.off());
            appendRestoreOps(ops, true, null);
            ok = DirectLedController.runBatch(ops);
            if (!ok) {
                // 衰了（多數第一下 OFF 都打不開）：response 話失敗，使用者會再按。
                Log.w(TAG, "pad set off failed");
            }
        }
        return HttpServer.ApiResponse.ok("{\"ok\":" + ok
                + ",\"minus\":" + padMinusLit
                + ",\"plus\":" + padPlusLit + "}");
    }

    /** 胸口 mute 燈（chest cmd 68）試燈：純粹點燈，不碰小智連線。
     *  注意：小智連線／斷線、實體 mute 鍵會按真實狀態改寫（與按下按鈕無關），
     *  所以這裡 fire-and-forget，不入 mirror。
     *  幀格式照抄 XiaozhiBridge（F8 8F 08 00 00 44 data sum ED），
     *  單發一次（之前連發三次，WebSocket 洗三行 chest_rcv，使用者嫌煩）。 */
    public HttpServer.ApiResponse ledMuteSet(Map<String, String> query) {
        boolean on = ApiValidator.requireBoolean(query, "on");
        byte data = (byte) (on ? 1 : 0);
        int sum = (8 + 68 + (data & 0xFF)) & 0xFF;
        byte[] frame = {(byte) 0xF8, (byte) 0x8F, 0x08, 0x00, 0x00,
                (byte) 68, data, (byte) sum, (byte) 0xED};
        boolean sent = false;
        try {
            sent = HardwareDirectManager.get(appContext).chest().sendRaw(frame);
        } catch (Throwable t) {
            Log.w(TAG, "mute LED send failed", t);
        }
        return HttpServer.ApiResponse.okBool(sent);
    }

    // 注意：不同於上方的 led/head/set 與 led/eye/set，這個「完全不」經過
    // Alpha2RobotApi／AIDL——AIDL 沒有「嘴部 LED」方法。它改走
    // MouthLedData，而自 beta6 起 MouthLedData 委派給 DirectLedController
    // （DRIVER_LOCK）——與其他每一次 /dev/led_eye 呼叫序列化，因為
    // 舊驅動程式在並行 open() 時會嚴重卡死（disco 嘴部與頭部／眼睛競爭，
    // 讓整個機器人當掉，既沒有 ANR，adb 也斷線）。已確認的欄位語意見 MouthLedData 的
    // javadoc。
    //
    // 簡化為在此硬體上確認可用的兩種效果：呼吸效果
    // （速度可調，100-1000ms）與關閉。測試中 effectMode 為 1 以外的值
    // 都不會發光，因此這裡沒有第三種「恆亮、不呼吸」的預設——
    // 嘗試過什麼見 README。也會在 TTS 開始／結束前後自動
    // 觸發——見上方 startMouthLedForTts()／
    // stopMouthLedForTts()，以及它們在 speech/tts、
    // onServerPlayEnd 與 Android TTS UtteranceProgressListener 中的呼叫處。
    public HttpServer.ApiResponse ledMouthSet(Map<String, String> query) {
        String mouthPreset = ApiValidator.requireMouthPreset(query);
        if ("off".equals(mouthPreset)) {
            boolean ok = MouthLedData.off().apply();
            return HttpServer.ApiResponse.okBool(ok);
        }
        int speed = ApiValidator.requireMouthSpeed(query);
        boolean ok = MouthLedData.breathing(speed).apply();
        return HttpServer.ApiResponse.okBool(ok);
    }

    public HttpServer.ApiResponse debugJniLed(Map<String, String> query) {
        // 直接試 /dev/led_eye 這個 JNI driver 的各個 native
        // function（眼/頭/嘴/pad 全部走這條路）。
        // 很可能也是同一個 driver 另一個 ioctl (例如尚未用過的 ledSetOn(i))。
        // func=on&i=N -> ledSetOn(N); func=eye/head&a1..a8 -> 對應 setter。
        String func = ApiValidator.requireDebugLedFunc(query);
        if (HardwareVersion.is2Mic()) {
            // 2-mic 沒有 /dev/led_eye：off/head/eye 經 DirectLedController 落
            // 頭板串口；ledSetOn(pad/wifi) 這部機沒有。
            if ("off".equals(func)) {
                boolean ok = DirectLedController.setOff();
                return HttpServer.ApiResponse.ok(
                        "{\"ok\":" + ok + ",\"mode\":\"2mic-serial\"}");
            }
            if ("on".equals(func)) {
                return HttpServer.ApiResponse.ok(
                        "{\"ok\":false,\"unsupported\":\"ledSetOn not present on alpha2_10002\"}");
            }
            int[] a = new int[8];
            for (int k = 0; k < 8; k++) {
                a[k] = ApiValidator.requireIntRange(query, "a" + (k + 1), 0, 255);
            }
            boolean r = "eye".equals(func)
                    ? DirectLedController.setEye5MicRaw(a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7])
                    : DirectLedController.setHead5MicRaw(a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7]);
            return HttpServer.ApiResponse.ok("{\"ok\":" + r + ",\"mode\":\"2mic-serial\",\"args\":"
                    + java.util.Arrays.toString(a).replace(" ", "") + "}");
        }
        // 以及照舊排全局驅動鎖：不要在 disco 高頻打燈途中另起 open。
        if ("off".equals(func)) {
            final boolean[] res = new boolean[2];
            DirectLedController.runExclusive(() -> {
                res[0] = LedControl.open();
                res[1] = LedControl.ledSetOFF(0);
                LedControl.close();
            });
            // OFF 會連嘴一起清，補回（之前呼正在吸時才補）。
            DirectLedController.restoreMouthAfterOff();
            // raw 反轉慣例：false＝ioctl 成功。之前一律 ok:true，連 open 失敗都報成功。
            boolean offOk = res[0] && !res[1];
            Log.i(TAG, "ledSetOFF open=" + res[0] + " raw=" + res[1]);
            return HttpServer.ApiResponse.ok(
                    "{\"ok\":" + offOk + ",\"open\":" + res[0] + ",\"raw\":" + res[1] + "}");
        }
        final boolean[] openOk = new boolean[1];
        final String[] rbody = new String[1];
        try {
            DirectLedController.runExclusive(() -> {
                openOk[0] = LedControl.open();
                if (!openOk[0]) {
                    // 打不開就不要碰 ioctl（之前照打，close 白跑，還要回 ok:true 呃人）。
                    rbody[0] = "{\"ok\":false,\"open\":false}";
                    return;
                }
                try {
                    if ("on".equals(func)) {
                        int i = ApiValidator.requireIntRange(query, "i", 0, 255);
                        boolean r = LedControl.ledSetOn(i);
                        Log.i(TAG, "ledSetOn(" + i + ") open=" + openOk[0] + " raw=" + r);
                        rbody[0] = "{\"ok\":" + !r + ",\"open\":" + openOk[0] + ",\"raw\":" + r + "}";
                        return;
                    }
                    int[] a = new int[8];
                    for (int k = 0; k < 8; k++) {
                        a[k] = ApiValidator.requireIntRange(query, "a" + (k + 1), 0, 255);
                    }
                    boolean r;
                    if ("eye".equals(func)) {
                        r = LedControl.ledSetEye(a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7]);
                    } else {
                        r = LedControl.ledSetHead(a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7]);
                    }
                    Log.i(TAG, "ledSet" + func + " open=" + openOk[0]
                            + " raw=" + r + " args=" + java.util.Arrays.toString(a));
                    rbody[0] = "{\"ok\":" + !r + ",\"open\":" + openOk[0]
                            + ",\"raw\":" + r + ",\"args\":"
                            + java.util.Arrays.toString(a).replace(" ", "") + "}";
                } finally {
                    try {
                        LedControl.close();
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            // runExclusive 掟（少見）／參數超範圍：不要 NPE 回 500，照回 ok:false。
            Log.w(TAG, "debugJniLed failed", t);
            return HttpServer.ApiResponse.ok("{\"ok\":false}");
        }
        // runExclusive 掟之前 rbody 未賦值的時候上面 catch 接住，現在一定非 null。
        return HttpServer.ApiResponse.ok(rbody[0] != null ? rbody[0] : "{\"ok\":false}");
    }

    public HttpServer.ApiResponse debugSerialSend(Map<String, String> query) {
        // raw serial 發送測試端點, 用來反推音量鍵 LED 和
        // 胸口 mute 鍵 LED 的控制指令 (headboard v1.1 上 alpha2services v1.0
        // 協議不合, 只要它一動作 MCU 就不再自動點燈, 要自己 app 補上)。port=head
        // 走 header_sendRawData (ttyS3), port=chest 走 chest_sendRawData
        // (ttyS1); hex 是完整 wire frame (f8 ... ed), 我們在 PC 側組以便再送出。
        String port = ApiValidator.optionalSerialPort(query);
        byte[] data = parseHexBytes(ApiValidator.require(query, "hex"));
        // pure-direct: 經 DirectSerialPort.sendRaw 透傳完整 wire 幀。
        boolean sent = "chest".equals(port)
                ? HardwareDirectManager.get(appContext).chest().sendRaw(data)
                : HardwareDirectManager.get(appContext).head().sendRaw(data);
        UbxErrorCode.API_ERROR_CODE code = MainActivity.directCode(sent);
        Log.i(TAG, "debug/serial/send port=" + port + " hex=" + MainActivity.toHex(data, data.length)
                + " -> " + code.name());
        return HttpServer.ApiResponse.ok("{\"ok\":"
                + (code == UbxErrorCode.API_ERROR_CODE.API_ERROR_SUCCEED) + ",\"code\":\""
                + code.name() + "\"}");
    }

    /** 將「f8 8f 08 ...」樣式的十六進位字串（空格／冒號可有可無，不分大小寫）
     * 解析回原始位元組，供 debug/serial/send 端點使用。遇到無效內容時回傳空
     * 陣列。 */
    private static byte[] parseHexBytes(String hex) {
        String cleaned = hex.replaceAll("[^0-9a-fA-F]", "");
        int n = cleaned.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Integer.parseInt(cleaned.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    // -- MCP tools (XiaozhiBridge callTool switch 轉調) --

    /** self.robot.led_set_head 本體 (XiaozhiBridge 轉調)。
     *  pure-direct: 經 JNI 直驅，單發即穩住。
     *  與 HTTP 一套驗證（preset 枚舉＋color 1-7＋brightness 1-9），不合即報錯，
     *  不靜默 clamp／不靜默當 long（之前錯值直落 JNI／錯 preset 靜默變 long）。 */
    public SonarCenter.McpResult mcpLedSetHead(org.json.JSONObject arguments) {
        String preset = arguments.optString("preset", "long");
        if (!"long".equals(preset) && !"flash".equals(preset) && !"breathe".equals(preset)
                && !"chase".equals(preset) && !"dual".equals(preset) && !"stop".equals(preset)) {
            return SonarCenter.McpResult.err(
                    "preset must be one of [long, flash, breathe, chase, dual, stop], got: " + preset);
        }
        UbxErrorCode.API_ERROR_CODE code;
        if ("stop".equals(preset)) {
            code = MainActivity.directCode(DirectLedController.stopHead5Mic());
        } else {
            if (!arguments.has("color") || !arguments.has("brightness")) {
                return SonarCenter.McpResult.err("color and brightness are required unless preset=stop");
            }
            int color = arguments.optInt("color");
            int brightness = arguments.optInt("brightness");
            if (color < ApiValidator.LED_COLOR_MIN || color > ApiValidator.LED_COLOR_MAX) {
                return SonarCenter.McpResult.err("color must be between "
                        + ApiValidator.LED_COLOR_MIN + " and " + ApiValidator.LED_COLOR_MAX
                        + ", got: " + color);
            }
            if (brightness < ApiValidator.LED_BRIGHTNESS_MIN
                    || brightness > ApiValidator.LED_BRIGHTNESS_MAX) {
                return SonarCenter.McpResult.err("brightness must be between "
                        + ApiValidator.LED_BRIGHTNESS_MIN + " and " + ApiValidator.LED_BRIGHTNESS_MAX
                        + ", got: " + brightness);
            }
            int[] pp = headPresetParams(preset, -1);
            int p5 = pp[0], p6 = pp[1], p8 = pp[2];
            code = MainActivity.directCode(DirectLedController.setHead5MicRaw(color, brightness, 31, 31, p5, p6, Integer.MAX_VALUE, p8));
        }
        boolean hReady = headerReady();
        return new SonarCenter.McpResult(!MainActivity.isOk(code) || !hReady,
                String.valueOf(code) + " (headerReady=" + hReady + ")");
    }

    /** self.robot.led_set_eye 本體 (XiaozhiBridge 轉調)。pure-direct: 經 JNI 直驅。
     *  與 HTTP 一套驗證——眼燈無 breathe（之前 "breathe" 靜默變 long，與 schema
     *  講的不對），錯 preset 即報錯。 */
    public SonarCenter.McpResult mcpLedSetEye(org.json.JSONObject arguments) {
        String preset = arguments.optString("preset", "long");
        if (!"long".equals(preset) && !"flash".equals(preset) && !"chase".equals(preset)
                && !"dual".equals(preset) && !"stop".equals(preset)) {
            return SonarCenter.McpResult.err(
                    "preset must be one of [long, flash, chase, dual, stop]"
                            + " (eye has no breathe), got: " + preset);
        }
        UbxErrorCode.API_ERROR_CODE code;
        if ("stop".equals(preset)) {
            code = MainActivity.directCode(DirectLedController.stopEye5Mic());
        } else {
            if (!arguments.has("color") || !arguments.has("brightness")) {
                return SonarCenter.McpResult.err("color and brightness are required unless preset=stop");
            }
            int color = arguments.optInt("color");
            int brightness = arguments.optInt("brightness");
            if (color < ApiValidator.LED_COLOR_MIN || color > ApiValidator.LED_COLOR_MAX) {
                return SonarCenter.McpResult.err("color must be between "
                        + ApiValidator.LED_COLOR_MIN + " and " + ApiValidator.LED_COLOR_MAX
                        + ", got: " + color);
            }
            if (brightness < ApiValidator.LED_BRIGHTNESS_MIN
                    || brightness > ApiValidator.LED_BRIGHTNESS_MAX) {
                return SonarCenter.McpResult.err("brightness must be between "
                        + ApiValidator.LED_BRIGHTNESS_MIN + " and " + ApiValidator.LED_BRIGHTNESS_MAX
                        + ", got: " + brightness);
            }
            int[] pp = eyePresetParams(preset, -1);
            int p5 = pp[0], p6 = pp[1], p8 = pp[2];
            code = MainActivity.directCode(DirectLedController.setEye5MicRaw(color, brightness, 255, 255, p5, p6, Integer.MAX_VALUE, p8));
        }
        boolean eReady = headerReady();
        return new SonarCenter.McpResult(!MainActivity.isOk(code) || !eReady,
                String.valueOf(code) + " (headerReady=" + eReady + ")");
    }

    /** self.robot.led_set_mouth 本體 (XiaozhiBridge 轉調)。
     *  與 HTTP 一套驗證（preset 枚舉＋speed 100-1000）：之前打錯 preset
     *  （如 "flash"）靜默變 breathing，speed 超範圍直落——家下即報錯。 */
    public SonarCenter.McpResult mcpLedSetMouth(org.json.JSONObject arguments) {
        String preset = arguments.optString("preset", "breathing");
        if (!"breathing".equals(preset) && !"off".equals(preset)) {
            return SonarCenter.McpResult.err(
                    "preset must be one of [breathing, off], got: " + preset);
        }
        boolean ok;
        if ("off".equals(preset)) {
            ok = MouthLedData.off().apply();
        } else {
            // 不帶默認 150，與 HTTP requireMouthSpeed 看齊（之前默認 0，
            // 但 0 出範圍次次都錯，不帶即錯）。
            int speedMs = arguments.optInt("speed_ms", 150);
            if (speedMs < ApiValidator.LED_MOUTH_SPEED_MIN_MS
                    || speedMs > ApiValidator.LED_MOUTH_SPEED_MAX_MS) {
                return SonarCenter.McpResult.err("speed_ms must be between "
                        + ApiValidator.LED_MOUTH_SPEED_MIN_MS + " and "
                        + ApiValidator.LED_MOUTH_SPEED_MAX_MS + ", got: " + speedMs);
            }
            ok = MouthLedData.breathing(speedMs).apply();
        }
        return new SonarCenter.McpResult(!ok, "ok=" + ok);
    }
}



