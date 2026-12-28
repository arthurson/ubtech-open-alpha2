package com.open.alpha2;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;

import com.ubtechinc.alpha.hardware.DirectLedController;
import com.ubtechinc.alpha.hardware.HardwareDirectManager;
import com.ubtechinc.alpha.hardware.HardwareVersion;
import com.ubtechinc.alpha.hardware.RobotWire;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 省電模式／關機／重開機（面板 Status tab 三個掣；省電是同一個鍵切換入／離）。經胸板／頭板串口發命令，不用 Android
 * broadcast（舊 misc/power_save 就係發 broadcast 俾已不存在嘅 alpha2services，假活，已移除）。
 *
 * <p>關機跟原廠 Alpha2Services 1.1.7.3 嘅 {@code processPowerOff()}：
 * <ol>
 * <li>胸板 cmd 0x02（{@code CHEST_CMD_STOP}，firmware 實際當係「APP power off」；
 *     V142 會坐低＋放舵機＋切頭部電源，V352 反組譯：payload[0]==0 先動作）；</li>
 * <li>頭板 cmd 0x16（{@code HEAD_SHUTDOWN}），同原廠一樣兩條命令前後腳送；</li>
 * <li>等 500ms 俾 MCU 收 frame，再反射 {@code IPowerManager.shutdown(false, true)}。</li>
 * </ol>
 *
 * <p><b>無參數命令要送一個 0x00：</b>原廠 1.1.7.3 的
 * {@code Alpha2SerialPortService} 組幀時，即使 caller 傳 {@code null, len=0}，
 * 都會喺 cmd 後面補一個 0x00（{@code f.b()}：i==0 時 {@code bArr[6]=0}、LEN=8）。
 * V352 胸板同頭板 handler 會直接讀 {@code payload[0]}，所以本 App 以前送
 * LEN=7、完全冇 payload 嘅 0x02／0x16／0x21，firmware 讀到嘅其實係 checksum
 * （非 0），結果關機被當成其他動作、重開機被忽略。以下三條電源命令全部跟原廠
 * 送 {@code [00]}。</p>
 * 關機最後一步反射 {@code IPowerManager.shutdown} 要系統／priv-app 權限，普通 sideload
 * App 會 SecurityException；但胸板 0x02[00] 已足夠令呢部機真正斷電（實機驗證），
 * 所以 API 的 {@code ok} 代表 handshake 兩幀已寫入串口。
 *
 * <p>0x83（胸板通知 Android 關機）亦走同一套 handshake，見
 * {@link #sendShutdownFramesAfter(Context, long)}。關機告別 TTS 已移除，
 * 停播後直接送 frame，唔再等 2 秒。
 *
 * <p>省電模式跟原廠 {@code robotTakeARest(boolean)}：
 * <ul>
 * <li>進入：關頭燈（2-mic 頭板 0x0B [0,0]；5-mic 全燈關）→ 停動作／TTS／小智播放 →
 *     記低「省電中」→ 胸板 0x40 [1,1]（機身會蹲低）；</li>
 * <li>離開：關頭燈 → 清「省電中」→ 若胸板回報「充電時播放」已開就先送 0x35 [1] →
 *     胸板 0x40 [0,0] → 面板／API 直接離開時 500ms 後送固定站姿企返起身。
 *     原廠喺頭鍵 6（open-alpha2＝雙鍵總停 0x5e）會自動離開，該路徑本身會播
 *     蹲下站起回位動作，所以唔再重複送站姿，見
 *     {@link #exitPowerSaveIfNeeded(Context)}。</li>
 * </ul>
 *
 * <p>重開機：保留原廠 {@code startRebootSystem()} 嘅頭板 0x21[00]（硬體 parity），
 * 但實機證實 0x21 只 reset 頭板 MCU，唔會重開 Android。真正重開用
 * {@code setprop sys.powerctl reboot}：呢部 Android 5.1 嘅 property service 准許
 * app UID 寫 {@code sys.powerctl}（已用 run-as 以 app UID 實測），init 收到就會
 * {@code android_reboot(ANDROID_RB_RESTART)}。重開掣因此唔再係假活。
 */
final class PowerControl {
    private static final String TAG = "PowerControl";
    /** 單幀試驗路徑的預設值（有 target／cmd／param override 時才用）。 */
    private static final int POWER_OFF_DEFAULT_CMD = RobotWire.HEAD_SHUTDOWN;       // 頭部關機
    private static final int REBOOT_DEFAULT_CMD = RobotWire.HEADER_SYSTEM_REBOOT;  // 頭部重開機
    private static final int PARAM_MAX_BYTES = 16;
    private static final long ANDROID_SHUTDOWN_DELAY_MS = 500L;
    /** 等 HTTP 回應同頭板 0x21 frame 寫完，先叫 init 重開。 */
    private static final long ANDROID_REBOOT_DELAY_MS = 800L;
    /**
     * 原廠無參數命令的線上格式：cmd 後補一個 0x00（LEN=8），唔係 LEN=7 空 payload。
     * 0x02／0x16／0x21 handler 會讀 payload[0]，冇呢個 byte 就會讀到 checksum。
     */
    private static final byte[] ZERO_PARAM = new byte[]{0};

    /**
     * 跨 process 關機標記（app 私有 SharedPreferences，唔喺會被卸載嘅 internal_sd）。
     *
     * <p>胸板 0x02 已經令機械人坐低之後，Android 關機卸載 internal_sd 會殺死持有 model
     * 檔案嘅 app；ActivityManager 喺關機途中會重啟仲喺 stack 頂嘅 MainActivity。新 process
     * 再行一次開機流程就會送 0x03 固定站姿，令機械人「坐低、企返起身、再斷電」。
     * 新 process 一開 onCreate 見到呢個標記就即刻 finish，跳過所有開機站姿／初始化。</p>
     */
    private static final String PREF_SHUTDOWN_ELAPSED = "shutdown_in_progress_elapsed";
    /** 關機途中 app 被重啟嘅窗口；過咗當舊標記（例如 Android shutdown 失敗或用戶重開 app）。 */
    private static final long SHUTDOWN_GUARD_WINDOW_MS = 30000L;

    /** 原廠 processPowerOff() 只行一次；0x83 可能重複上報，靠這個鎖擋（唔重播 TTS）。 */
    private static final AtomicBoolean shutdownStarted = new AtomicBoolean(false);
    /** Android shutdown 反射進行中；失敗會解鎖，容許面板再試。 */
    private static final AtomicBoolean androidShutdownAttempting = new AtomicBoolean(false);
    /** Android reboot 排程中，避免連按開幾條 thread。 */
    private static final AtomicBoolean androidRebootAttempting = new AtomicBoolean(false);

    /** 原廠 isInSavePower。 */
    private static final AtomicBoolean inSavePower = new AtomicBoolean(false);
    /** 離開省電嘅企返起身排程；快速連按時只保留最新一次。 */
    private static final AtomicInteger standUpGeneration = new AtomicInteger();
    /** 原廠 mOpenChargePlay：來自胸板對 0x35 [2] 查詢嘅回覆（payload[2]!=0＝開）。 */
    private static volatile boolean chargePlayOpen = false;

    private PowerControl() {}

    static HttpServer.ApiResponse powerSaveResponse(Context ctx, Map<String, String> query) {
        boolean on = ApiValidator.requireBoolean(query, "on");
        HardwareDirectManager hw = HardwareDirectManager.get(ctx);
        boolean sent = on ? enterPowerSave(hw) : leavePowerSave(hw, true);
        Log.i(TAG, "power_save on=" + on + " chest cmd 0x40 -> " + sent
                + " chargePlay=" + chargePlayOpen);
        byte v = (byte) (on ? 1 : 0);
        // 面板只有一個省電鍵，response 帶實際狀態俾前端更新按鈕文字。
        return HttpServer.ApiResponse.ok("{\"ok\":" + sent
                + ",\"code\":\"" + MainActivity.directCode(sent) + "\""
                + ",\"target\":\"chest\""
                + ",\"cmd\":64"
                + ",\"param\":\"" + toHex(new byte[]{v, v}) + "\""
                + ",\"powerSave\":" + inSavePower.get() + "}");
    }

    /** 原廠 robotTakeARest(true)。0x40 [1,1] 會令機身蹲低，離開時才送站姿企返起身。 */
    private static boolean enterPowerSave(HardwareDirectManager hw) {
        stopStateLed(hw);
        // 對應原廠 stopActionPlay／onStopPlay／stopSpeechAndEnterIdleMode／STOPTTS broadcast。
        MainActivity.prepareForShutdown();
        boolean sent = hw.chest().sendPowerSave(true);
        inSavePower.set(sent);
        return sent;
    }

    /**
     * 原廠 robotTakeARest(false)。{@code standUp} true 時（面板／API 直接離開）
     * 再送固定站姿企返起身；頭鍵總停等路徑本身會播回位動作，傳 false 免得打架。
     */
    private static boolean leavePowerSave(HardwareDirectManager hw, boolean standUp) {
        stopStateLed(hw);
        if (chargePlayOpen) hw.chest().setChargePlay(true);
        boolean sent = hw.chest().sendPowerSave(false);
        if (sent) {
            inSavePower.set(false);
            if (standUp) scheduleStandUp(500L);
        }
        return sent;
    }

    /** 背景送固定站姿；快速連按離開時用 generation 棄掉舊排程。 */
    private static void scheduleStandUp(long delayMs) {
        final int gen = standUpGeneration.incrementAndGet();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(Math.max(0L, delayMs));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (gen != standUpGeneration.get()) return;
                boolean ok = MainActivity.standUpForPowerSave();
                Log.i(TAG, "power save stand-up -> " + ok);
            }
        }, "power-save-standup").start();
    }

    /**
     * 原廠 checkPowerSave()：頭鍵 6（雙鍵總停）、播動作時，若省電中就先離開省電。
     * 原廠之後 sleep 100ms 再行動作；呢度唔 sleep（呼叫方可能係 main thread）。
     */
    static void exitPowerSaveIfNeeded(Context ctx) {
        if (inSavePower.get()) {
            leavePowerSave(HardwareDirectManager.get(ctx), false);
        }
    }

    /** 原廠 isInSavePower；面板單鍵靠佢決定按鈕顯示「進入」定「離開」。 */
    static boolean isInSavePower() {
        return inSavePower.get();
    }

    /** 原廠 mOpenChargePlay（胸板 0x8A 處理用）。 */
    static boolean isChargePlayOpen() {
        return chargePlayOpen;
    }

    /** 胸板回幀：0x35 查詢回覆（payload [35, ?, open]，長度 2 嘅係純 ACK）更新充電播放狀態。 */
    static void onChestFrame(byte[] payload, int plen) {
        if (plen >= 3 && payload[0] == RobotWire.CHEST_CMD_CHANGE_PLAY) {
            chargePlayOpen = payload[2] != 0;
        }
    }

    /** 原廠 stopEyeLED()：2-mic 頭板 0x0B [0,0]；5-mic ledSetOFF（全燈關）。 */
    private static void stopStateLed(HardwareDirectManager hw) {
        try {
            if (HardwareVersion.is2Mic()) {
                hw.head().send(RobotWire.HEAD_CMD_EYE_LED, new byte[]{0, 0});
            } else {
                DirectLedController.setOff();
            }
        } catch (Throwable t) {
            Log.w(TAG, "stopStateLed failed", t);
        }
    }

    /**
     * 關機。預設（冇 override）跟原廠 handshake：胸板 0x02 → 頭板 0x16 →
     * 500ms 後嘗試 Android shutdown。有 target／cmd／param 任何一個就保留舊單幀
     * 試驗路徑，方便真機試唔同組合。
     */
    static HttpServer.ApiResponse powerOffResponse(Context ctx, Map<String, String> query) {
        if (query.containsKey("target") || query.containsKey("cmd") || query.containsKey("param")) {
            return experimentalSend(ctx, query, "power_off", POWER_OFF_DEFAULT_CMD);
        }
        boolean first = beginShutdown(ctx);
        // 同原廠一樣先停動作／播放，免得動作播放同胸板「坐低／放舵機」打架。
        MainActivity.prepareForShutdown();
        HardwareDirectManager hw = HardwareDirectManager.get(ctx);
        // 原廠 f.b() 對 len=0 都會補一個 0x00；V352 handler 靠 payload[0]==0 分辨真關機。
        boolean chest = hw.chest().send(RobotWire.CHEST_CMD_STOP, ZERO_PARAM);
        boolean head = hw.head().send(RobotWire.HEAD_SHUTDOWN, ZERO_PARAM);
        Log.i(TAG, "power_off handshake chest 0x02[00]=" + chest + " head 0x16[00]=" + head
                + " first=" + first);
        // 每次按都再排一次 Android shutdown；反射失敗會解鎖，容許重試。
        boolean scheduled = scheduleAndroidShutdown(ANDROID_SHUTDOWN_DELAY_MS);
        return resultBoth(chest && head, chest, head, scheduled);
    }

    /**
     * 重開機：先送原廠頭板 0x21[00]（硬體 parity），再排 Android reboot。
     * 0x21 只 reset 頭板 MCU；真正成部機重開靠 {@code setprop sys.powerctl reboot}，
     * 已用 app UID 實機驗證。有 target／cmd／param 任何一個就保留單幀試驗路徑。
     */
    static HttpServer.ApiResponse rebootResponse(Context ctx, Map<String, String> query) {
        if (query.containsKey("target") || query.containsKey("cmd") || query.containsKey("param")) {
            return experimentalSend(ctx, query, "reboot", REBOOT_DEFAULT_CMD);
        }
        boolean sent = HardwareDirectManager.get(ctx).head()
                .send(RobotWire.HEADER_SYSTEM_REBOOT, ZERO_PARAM);
        boolean scheduled = scheduleAndroidReboot(ANDROID_REBOOT_DELAY_MS);
        Log.i(TAG, "reboot head cmd 0x21[00] -> " + sent
                + " androidRebootScheduled=" + scheduled);
        return resultReboot(sent, scheduled);
    }

    /**
     * 0x83（胸板通知 Android 關機）用：停播後等 {@code preDelayMs}（本 App 傳 0，
     * 因為關機告別 TTS 已移除），再送胸板 0x02＋頭板 0x16，
     * 再等 500ms 先嘗試 Android shutdown。呼叫方要先 {@link #beginShutdown(Context)}。
     */
    static void sendShutdownFramesAfter(Context ctx, long preDelayMs) {
        final Context app = ctx.getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(Math.max(0L, preDelayMs));
                    HardwareDirectManager hw = HardwareDirectManager.get(app);
                    boolean chest = hw.chest().send(RobotWire.CHEST_CMD_STOP, ZERO_PARAM);
                    boolean head = hw.head().send(RobotWire.HEAD_SHUTDOWN, ZERO_PARAM);
                    Log.i(TAG, "shutdown notify: chest 0x02[00]=" + chest + " head 0x16[00]=" + head);
                    scheduleAndroidShutdown(ANDROID_SHUTDOWN_DELAY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    Log.w(TAG, "shutdown handshake interrupted");
                } catch (Throwable t) {
                    Log.w(TAG, "shutdown handshake failed", t);
                }
            }
        }, "power-off-handshake").start();
    }

    /** 低電量保護（DeviceStatus，≤10%）：進入省電；回傳胸板 0x40 [1,1] 是否寫入。 */
    static boolean lowBatteryEnterPowerSave(Context ctx) {
        return enterPowerSave(HardwareDirectManager.get(ctx));
    }

    /** 低電量保護（DeviceStatus，≤5%）：同面板「關機」一樣行原廠 handshake（胸板 0x02 → 頭板 0x16 → Android shutdown）。 */
    static void lowBatteryPowerOff(Context ctx) {
        powerOffResponse(ctx, java.util.Collections.<String, String>emptyMap());
    }

    /**
     * 低電量保護（DeviceStatus，開始充電）：回復正常。清關機旗標（Android 關機若冇權限，
     * 機身未必真係斷電），再離開省電並自動站起。呼叫方要先解 MotionLock。
     */
    static void lowBatteryRestore(Context ctx) {
        shutdownStarted.set(false);
        clearShutdownInProgress(ctx);
        leavePowerSave(HardwareDirectManager.get(ctx), true);
    }

    /** 回 false 代表程序內已經有人開始關機（0x83 重複上報／面板重複按）。 */
    static boolean beginShutdown(Context ctx) {
        boolean first = shutdownStarted.compareAndSet(false, true);
        // 同步寫入：送出 0x02 之後程序隨時會被關機流程殺死。
        markShutdownInProgress(ctx);
        return first;
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static void markShutdownInProgress(Context ctx) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putLong(PREF_SHUTDOWN_ELAPSED, SystemClock.elapsedRealtime()).commit();
        } catch (Throwable t) {
            Log.w(TAG, "markShutdownInProgress failed", t);
        }
    }

    static void clearShutdownInProgress(Context ctx) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().remove(PREF_SHUTDOWN_ELAPSED).commit();
        } catch (Throwable t) {
            Log.w(TAG, "clearShutdownInProgress failed", t);
        }
    }

    /**
     * Android 正喺關機途中（同一次開機、30 秒內曾 beginShutdown）？
     * 供 MainActivity.onCreate 擋走被 ActivityManager 重啟後嘅開機站姿。
     */
    static boolean isShutdownInProgress(Context ctx) {
        if (ctx == null) return false;
        try {
            SharedPreferences sp = prefs(ctx);
            long at = sp.getLong(PREF_SHUTDOWN_ELAPSED, -1L);
            if (at < 0L) return false;
            long now = SystemClock.elapsedRealtime();
            // now < at 代表 reboot 後 elapsedRealtime 重新計過；過窗代表舊標記。
            if (now >= at && now - at <= SHUTDOWN_GUARD_WINDOW_MS) return true;
            clearShutdownInProgress(ctx);
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "isShutdownInProgress failed", t);
            return false;
        }
    }

    private static boolean scheduleAndroidShutdown(long delayMs) {
        if (!androidShutdownAttempting.compareAndSet(false, true)) return false;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(Math.max(0L, delayMs));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    androidShutdownAttempting.set(false);
                    return;
                }
                try {
                    shutdownAndroid();
                } finally {
                    // 成功就斷電，程序即將消失；失敗就解鎖俾面板再試。
                    androidShutdownAttempting.set(false);
                }
            }
        }, "power-off-android").start();
        return true;
    }

    /**
     * 原廠 AlphaMainSeviceImpl.shutdownAndroid() 同一招：反射
     * {@code IPowerManager.shutdown(false, true)}。普通 sideload（非 system／priv-app）
     * 會 SecurityException，這裡只 log，不 crash，亦不假裝成功。
     *
     * @return true 代表反射 invoke 成功（唔代表硬件一定即刻斷電）。
     */
    static boolean shutdownAndroid() {
        try {
            Class<?> serviceManager = Class.forName("android.os.ServiceManager");
            Method getService = serviceManager.getMethod("getService", String.class);
            Object powerBinder = getService.invoke(null, Context.POWER_SERVICE);
            Class<?> stub = Class.forName("android.os.IPowerManager$Stub");
            Method asInterface = stub.getMethod("asInterface", IBinder.class);
            Object powerManager = asInterface.invoke(null, powerBinder);
            Method shutdown = powerManager.getClass().getMethod("shutdown", boolean.class, boolean.class);
            shutdown.invoke(powerManager, false, true);
            Log.i(TAG, "shutdownAndroid: IPowerManager.shutdown(false,true) invoked");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "shutdownAndroid unavailable (normal app lacks system REBOOT/SHUTDOWN permission): " + t);
            return false;
        }
    }

    /**
     * 排 Android 重開：等 {@code delayMs}（俾 HTTP 回應同 0x21 frame 寫完），
     * 再 {@code setprop sys.powerctl reboot}。init 收到 {@code sys.powerctl=reboot}
     * 會直接 {@code android_reboot(ANDROID_RB_RESTART)}。
     *
     * <p>呢部機嘅 property service 准 app UID 寫 {@code sys.powerctl}（用
     * {@code run-as com.open.alpha2} 以 app UID 實測成功）；唔同 Android 版本／
     * ROM 可能收緊權限，失敗只 log，唔 crash。
     *
     * @return true 代表已排程（唔代表 init 一定接受）
     */
    private static boolean scheduleAndroidReboot(long delayMs) {
        if (!androidRebootAttempting.compareAndSet(false, true)) return false;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(Math.max(0L, delayMs));
                    rebootAndroid();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    androidRebootAttempting.set(false);
                }
            }
        }, "power-reboot-android").start();
        return true;
    }

    /**
     * 以 app UID 執行 {@code /system/bin/setprop sys.powerctl reboot}。
     * 成功時部機會即刻斷線重開，所以 {@code waitFor()} 可能永遠唔返；
     * 呢個 method 只喺背景 thread 行，唔會阻塞 HTTP 回應。
     */
    static boolean rebootAndroid() {
        try {
            Process p = Runtime.getRuntime().exec(
                    new String[]{"/system/bin/setprop", "sys.powerctl", "reboot"});
            int rc = p.waitFor();
            Log.i(TAG, "rebootAndroid: setprop sys.powerctl reboot exit=" + rc);
            return rc == 0;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "rebootAndroid failed", t);
            return false;
        }
    }

    // -- MCP tools (XiaozhiBridge callTool switch 轉調)：同 HTTP 共用上面同一套 handshake --

    /** self.robot.power_save 本體：on=true 入省電，false 離開。 */
    static SonarCenter.McpResult mcpPowerSave(Context ctx, org.json.JSONObject arguments) {
        if (!arguments.has("on")) {
            return SonarCenter.McpResult.missingArg("on");
        }
        Object raw = arguments.opt("on");
        boolean on;
        if (raw instanceof Boolean) {
            on = ((Boolean) raw).booleanValue();
        } else if (raw instanceof String
                && ("true".equalsIgnoreCase((String) raw)
                        || "false".equalsIgnoreCase((String) raw))) {
            on = Boolean.parseBoolean((String) raw);
        } else {
            return SonarCenter.McpResult.err("on must be true or false");
        }
        Map<String, String> query = new java.util.HashMap<String, String>();
        query.put("on", on ? "true" : "false");
        return mcpFromApiResponse(powerSaveResponse(ctx, query));
    }

    /** self.robot.power_off 本體：預設原廠關機 handshake（唔接受試驗參數 override）。 */
    static SonarCenter.McpResult mcpPowerOff(Context ctx) {
        return mcpFromApiResponse(powerOffResponse(
                ctx, java.util.Collections.<String, String>emptyMap()));
    }

    /** self.robot.reboot 本體：預設頭板 0x21＋Android reboot（唔接受試驗參數 override）。 */
    static SonarCenter.McpResult mcpReboot(Context ctx) {
        return mcpFromApiResponse(rebootResponse(
                ctx, java.util.Collections.<String, String>emptyMap()));
    }

    /** 將 PowerControl HTTP 回應轉成 MCP 結果：body 原樣做 resultText，ok=false 或非 200 即 isError。 */
    private static SonarCenter.McpResult mcpFromApiResponse(HttpServer.ApiResponse response) {
        if (response == null) {
            return SonarCenter.McpResult.err("no response");
        }
        if (response.status >= 400) {
            return SonarCenter.McpResult.err(response.body);
        }
        boolean ok;
        try {
            ok = new org.json.JSONObject(response.body).optBoolean("ok", false);
        } catch (org.json.JSONException e) {
            return SonarCenter.McpResult.err("invalid response: " + response.body);
        }
        return new SonarCenter.McpResult(!ok, response.body);
    }

    private static HttpServer.ApiResponse experimentalSend(Context ctx, Map<String, String> query,
                                                           String what, int defaultCmd) {
        String target = ApiValidator.optionalEnum(query, "target", new String[]{"head", "chest"}, "head");
        int cmd = ApiValidator.optionalIntRange(query, "cmd", 0, 255, defaultCmd);
        byte[] param = parseHex(ApiValidator.optional(query, "param", ""));
        HardwareDirectManager hw = HardwareDirectManager.get(ctx);
        boolean sent = "chest".equals(target)
                ? hw.chest().send((byte) cmd, param)
                : hw.head().send((byte) cmd, param);
        Log.w(TAG, what + " " + target + " cmd 0x" + Integer.toHexString(cmd)
                + " param " + toHex(param) + " -> " + sent);
        return result(sent, target, cmd, param);
    }

    private static HttpServer.ApiResponse result(boolean sent, String target, int cmd, byte[] param) {
        return HttpServer.ApiResponse.ok("{\"ok\":" + sent
                + ",\"code\":\"" + MainActivity.directCode(sent) + "\""
                + ",\"target\":\"" + target + "\""
                + ",\"cmd\":" + cmd
                + ",\"param\":\"" + toHex(param) + "\"}");
    }

    /** 原廠 handshake 的回應：一次過交代胸板 0x02、頭板 0x16 同 Android shutdown 排程。 */
    private static HttpServer.ApiResponse resultBoth(boolean ok, boolean chest, boolean head,
                                                     boolean shutdownScheduled) {
        return HttpServer.ApiResponse.ok("{\"ok\":" + ok
                + ",\"code\":\"" + MainActivity.directCode(ok) + "\""
                + ",\"target\":\"chest+head\""
                + ",\"cmd\":" + (RobotWire.CHEST_CMD_STOP & 0xFF)
                + ",\"param\":\"00\""
                + ",\"chestOk\":" + chest
                + ",\"headOk\":" + head
                + ",\"headCmd\":" + (RobotWire.HEAD_SHUTDOWN & 0xFF)
                + ",\"headParam\":\"00\""
                + ",\"shutdownScheduled\":" + shutdownScheduled + "}");
    }

    /** 重開機的回應：頭板 0x21 frame 同 Android reboot 排程分開交代。 */
    private static HttpServer.ApiResponse resultReboot(boolean head, boolean androidScheduled) {
        boolean ok = head || androidScheduled;
        return HttpServer.ApiResponse.ok("{\"ok\":" + ok
                + ",\"code\":\"" + MainActivity.directCode(ok) + "\""
                + ",\"target\":\"head\""
                + ",\"cmd\":" + (RobotWire.HEADER_SYSTEM_REBOOT & 0xFF)
                + ",\"param\":\"00\""
                + ",\"headOk\":" + head
                + ",\"androidRebootScheduled\":" + androidScheduled + "}");
    }

    /** "" → 空；"0a1B" → {0x0A,0x1B}。奇數長度／非十六進位／超過 16 byte 即 400。 */
    static byte[] parseHex(String hex) {
        String h = hex == null ? "" : hex.trim();
        if (h.length() % 2 != 0 || h.length() > PARAM_MAX_BYTES * 2) {
            throw new IllegalArgumentException("parameter 'param' must be an even-length hex string of at most "
                    + PARAM_MAX_BYTES + " bytes, got: " + hex);
        }
        byte[] out = new byte[h.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(h.charAt(i * 2), 16);
            int lo = Character.digit(h.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("parameter 'param' must be hex digits only, got: " + hex);
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(java.util.Locale.US, "%02x", x & 0xFF));
        return sb.toString();
    }
}
