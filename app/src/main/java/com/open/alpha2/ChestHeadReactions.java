package com.open.alpha2;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import com.ubtechinc.alpha.hardware.HardwareDirectManager;
import com.ubtechinc.alpha.hardware.MotionLock;

import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 胸板／頭板上行 cmd 收到後「原廠自己會做」嘅動作（原廠 Alpha2Services 1.1.7.3
 * {@code AlphaMainSeviceImpl} 兩個 broadcast switch：{@code CHEST_ACTION}／{@code HEADER_ACTION}）。
 *
 * <p>已移植：
 * <ul>
 * <li>胸 0x80 低電旗標：param[0]==0（由「電量充足」轉「低電」，且未充電）→ 停動作（除非
 *     低電運動鎖已接管）＋播低電警告；param[0]==1 恢復「電量充足」。open-alpha2 自己嘅
 *     ≤10% 蹲下／&lt;5% 全停策略（DeviceStatus）照舊。</li>
 * <li>胸 0x94 電池升級結果：param[0]==0＝成功，只 publish 事件（原廠 broadcast function.master）。</li>
 * <li>胸 0x8A DC 狀態：拔電（param[0]==0）→ 若開咗「充電時播放」就停動作，並回發 0x8A [0]；
 *     插電 → 若開咗「充電時播放」就停動作＋播「蹲下站起」。</li>
 * <li>胸 0x8C 充電播放回應：param[0]==3，或 param[0]==5 且 param[1]&lt;=18 → 停動作＋播禁止動作提示。</li>
 * <li>胸 0x8D 過熱警示：param[0]==1 → 播「機器人溫度有點高」提示。</li>
 * <li>胸 0x92 過熱通知：param[0]==1 → 播「蹲下站起」，播完後胸板 0x19 [0] 關馬達電。</li>
 * <li>胸 0x89 觸摸板：param[1] 0＝左手壓力、1＝右手壓力（原廠只做工廠測試）→ publish 事件。</li>
 * <li>胸／頭 0x96：兩板之間原樣轉發（透明橋）。</li>
 * <li>頭 0x81 按鍵：4／5 音量、6／7 總停（先離開省電），見 {@link GestureCenter#onHeadMcuKey(int)}。</li>
 * <li>頭 0x83 跌倒方向：param[0]==1 仰躺（BackStand）、否則趴住（FrontStand）；
 *     只喺跌倒看門狗已開啟時先起身，否則只 publish 事件。</li>
 * <li>頭 0x82 聲源方向：只 publish 事件（原廠會讀 servo 19 轉頭，呢度未移植）。</li>
 * </ul>
 *
 * <p>所有會阻塞嘅動作（停動作要 join 播放線程、TTS、等動作播完）都丟去單線程 executor，
 * 唔阻串口接收線程。
 */
final class ChestHeadReactions {
    private static final String TAG = "ChestHeadReactions";

    /** 取目前嘅 App 元件（MainActivity 欄位有可能未建好，所以每次現取）。 */
    interface Host {
        Context context();
        ActionDirect actionDirect();
        TtsCenter tts();
        FallRecoveryCenter fall();
        GestureCenter gesture();
        /** 截停 UbxPlayer（原廠 stopActionPlay）。 */
        void stopAction();
    }

    private static final byte CHES_DC_STATE = (byte) 0x8A;
    private static final byte TRANSFORM = (byte) 0x96;
    private static final byte MOTOR_POWER = 0x19;

    /** 原廠 forbid_action_hint 只有英文預設值（zh 冇），呢度係繁中翻譯。 */
    static final String FORBID_ACTION_HINT_ZH =
            "「充電時播放」功能已關閉，如果需要我做動作，請先開啟此功能。";
    /** 原廠 tempreture_too_high（zh-rCN）轉繁體。 */
    static final String TOO_HOT_HINT_ZH = "機器人溫度有點高，請先讓我休息冷卻一下吧。";

    private static final long FORBID_HINT_GAP_MS = 10_000L;
    private static final long HOT_HINT_GAP_MS = 60_000L;
    private static final long SQUAT_GAP_MS = 60_000L;
    private static final long FALL_GAP_MS = 3_000L;
    /** 原廠聲源方向本身以 1 秒做節流，publish 同樣。 */
    private static final long SOUND_PUBLISH_GAP_MS = 1_000L;
    private static final long RELAY_ECHO_GAP_MS = 100L;
    private static final long SQUAT_WAIT_MAX_MS = 30_000L;

    private final Host host;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    /** 原廠 mPowerState：初始 Enough。 */
    private boolean powerEnough = true;
    private long lastForbidHintMs = -1;
    private long lastHotHintMs = -1;
    private long lastSquatMs = -1;
    private long lastFallMs = -1;
    private long lastSoundMs = -1;
    private byte[] lastRelayParams = null;
    private boolean lastRelayToHead = false;
    private long lastRelayMs = -1;

    ChestHeadReactions(Host host) {
        this.host = host;
    }

    // ---------------------------------------------------------------- 胸板

    /** @param payload [cmd, param...]（{@link MainActivity#stripSerialFrame}） */
    void onChestPayload(byte[] payload, int plen) {
        if (payload == null || plen < 1) return;
        byte[] params = Arrays.copyOfRange(payload, 1, plen);
        switch (payload[0] & 0xFF) {
            case 0x80:
                onPowerFlag(params);
                break;
            case 0x8A:
                onDcState(params);
                break;
            case 0x94:
                // alexa 版原廠 CHES_BATTERY_UPDATE_SUCCESS：param[0]==0＝電池升級成功。
                if (params.length >= 1) {
                    EventBus.get().publish("chest_battery_update",
                            "{\"success\":" + (params[0] == 0) + "}");
                }
                break;
            case 0x8C:
                onChargePlayRsp(params);
                break;
            case 0x8D:
                if (params.length >= 1 && params[0] == 1) {
                    speakThrottled(TOO_HOT_HINT_ZH, true);
                }
                break;
            case 0x92:
                if (params.length >= 1 && params[0] == 1) {
                    squatThenPowerOff();
                }
                break;
            case 0x89:
                onTouchBoard(params);
                break;
            case 0x96:
                relay(true, params);
                break;
            default:
                break;
        }
    }

    /**
     * 原廠 0x80：param[0]==0 低電、==1 充足；param[1]＝電量；5-mic 另有 param[2]==1＝充電中。
     * 1.1.7.3：Enough→Low 轉換時停動作＋隨機播 offline_power_lower；base.3.002 額外要求未充電
     * （呢度跟 base.3.002）。警告字句原廠字串抽唔到，下面係自擬。
     */
    private void onPowerFlag(byte[] params) {
        if (params.length < 1) return;
        if (params[0] == 1) {
            synchronized (this) { powerEnough = true; }
            return;
        }
        if (params[0] != 0) return;
        boolean charging = (params.length >= 3 && params[2] == 1)
                || (params.length == 2 && (params[1] & 0xFF) == 0xCC);
        synchronized (this) {
            if (!powerEnough) return;
            powerEnough = false;
        }
        final int pct = params.length >= 2 && (params[1] & 0xFF) <= 100 ? params[1] & 0xFF : -1;
        EventBus.get().publish("chest_low_battery",
                "{\"percent\":" + pct + ",\"charging\":" + charging + "}");
        if (charging) return;
        async(new Runnable() {
            @Override public void run() {
                if (!MotionLock.isLocked() && !MotionLock.isFull()) host.stopAction();
                TtsCenter tts = host.tts();
                if (tts != null) {
                    tts.speakAndroidTts(pct >= 0
                            ? "電量只剩百分之" + pct + "，請盡快幫我充電。"
                            : "電量偏低，請盡快幫我充電。", java.util.Locale.TRADITIONAL_CHINESE);
                }
            }
        });
    }

    private void onDcState(byte[] params) {
        if (params.length < 1) return;
        boolean chargePlay = PowerControl.isChargePlayOpen();
        if (params[0] == 0) {
            // 拔電：原廠先停動作（開咗充電播放先做），再回發 0x8A [0]。
            if (chargePlay) async(new Runnable() {
                @Override public void run() { host.stopAction(); }
            });
            HardwareDirectManager.get(host.context()).chest().send(CHES_DC_STATE, new byte[]{0});
        } else if (chargePlay) {
            // 插電：停動作＋播 action_stand_up（zh＝蹲下站起）。
            async(new Runnable() {
                @Override public void run() {
                    ActionDirect ad = host.actionDirect();
                    if (ad != null) ad.stopActionWithRecovery();
                }
            });
        }
    }

    private void onChargePlayRsp(byte[] params) {
        if (params.length < 1) return;
        boolean forbid = params[0] == 3
                || (params[0] == 5 && params.length >= 2 && params[1] <= 18);
        if (!forbid) return;
        Log.i(TAG, "0x8C charge-play rsp: forbid action param=" + PowerControl.toHex(params));
        EventBus.get().publish("chest_forbid_action",
                "{\"param\":\"" + PowerControl.toHex(params) + "\"}");
        async(new Runnable() {
            @Override public void run() {
                host.stopAction();
                speakThrottled(FORBID_ACTION_HINT_ZH, false);
            }
        });
    }

    private void onTouchBoard(byte[] params) {
        if (params.length < 2 || (params[1] != 0 && params[1] != 1)) return;
        EventBus.get().publish("chest_touch_board",
                "{\"hand\":\"" + (params[1] == 0 ? "left" : "right") + "\",\"param\":\""
                        + PowerControl.toHex(params) + "\"}");
    }

    /**
     * 原廠 0x92（CHES_SEND_TEMPBEYOND）：播 action_squat（zh＝蹲下站起）並
     * {@code setmIsClosePowerAfterCompleted(true)}，動作完咗發胸板 0x19 [0] 關馬達電。
     * 動作起唔到就唔關馬達電（站住時斷電會跌）。
     */
    private void squatThenPowerOff() {
        final long now = SystemClock.elapsedRealtime();
        synchronized (this) {
            if (lastSquatMs >= 0 && now - lastSquatMs < SQUAT_GAP_MS) return;
            lastSquatMs = now;
        }
        async(new Runnable() {
            @Override public void run() {
                boolean started = false;
                boolean off = false;
                ActionDirect ad = host.actionDirect();
                try {
                    if (ad != null) {
                        started = ad.playActionDirect(ActionDirect.STOP_RECOVERY_ACTION_ID)
                                == UbxErrorCode.API_ERROR_CODE.API_ERROR_SUCCEED;
                    }
                    if (started) {
                        Thread.sleep(400L);
                        long deadline = SystemClock.elapsedRealtime() + SQUAT_WAIT_MAX_MS;
                        while (ad.isPlaying() && SystemClock.elapsedRealtime() < deadline) {
                            Thread.sleep(200L);
                        }
                        if (!ad.isPlaying()) {
                            off = HardwareDirectManager.get(host.context()).chest()
                                    .send(MOTOR_POWER, new byte[]{0});
                        }
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (Throwable t) {
                    Log.w(TAG, "0x92 squat failed", t);
                }
                Log.i(TAG, "0x92 overheat: squat=" + started + " motorPowerOff(0x19 [0])=" + off);
                EventBus.get().publish("chest_overheat_squat",
                        "{\"squat\":" + started + ",\"motorPowerOff\":" + off + "}");
            }
        });
    }

    // ---------------------------------------------------------------- 頭板

    /** @param payload [cmd, param...] */
    void onHeadPayload(byte[] payload, int plen) {
        if (payload == null || plen < 1) return;
        byte[] params = Arrays.copyOfRange(payload, 1, plen);
        switch (payload[0] & 0xFF) {
            case 0x81:
                if (params.length >= 1) {
                    GestureCenter g = host.gesture();
                    if (g != null) g.onHeadMcuKey(params[0] & 0xFF);
                }
                break;
            case 0x82:
                onSoundDirection(params);
                break;
            case 0x83:
                onFallDirection(params);
                break;
            case 0x96:
                relay(false, params);
                break;
            default:
                break;
        }
    }

    private void onSoundDirection(byte[] params) {
        if (params.length < 2) return;
        long now = SystemClock.elapsedRealtime();
        synchronized (this) {
            if (lastSoundMs >= 0 && now - lastSoundMs < SOUND_PUBLISH_GAP_MS) return;
            lastSoundMs = now;
        }
        EventBus.get().publish("head_sound_direction",
                "{\"angle\":" + params[1] + ",\"param0\":" + params[0] + "}");
    }

    private void onFallDirection(byte[] params) {
        if (params.length < 1) return;
        final long now = SystemClock.elapsedRealtime();
        synchronized (this) {
            if (lastFallMs >= 0 && now - lastFallMs < FALL_GAP_MS) return;
            lastFallMs = now;
        }
        // 原廠：param[0]==1 → 「躺着起来」（仰躺），否則「趴着起来」（趴住）。
        final String side = params[0] == 1 ? "back" : "front";
        final FallRecoveryCenter fall = host.fall();
        final boolean handled = fall != null && !"off".equals(fall.fallState());
        EventBus.get().publish("head_fall_direction",
                "{\"side\":\"" + side + "\",\"handled\":" + handled + "}");
        if (handled) {
            async(new Runnable() {
                @Override public void run() {
                    fall.recoverResponse(Collections.singletonMap("side", side));
                }
            });
        }
    }

    // ---------------------------------------------------------------- 共用

    /** 0x96 兩板互轉；同一內容喺相反方向 100ms 內出現當回聲丟棄，防互踢。 */
    private void relay(boolean toHead, byte[] params) {
        long now = SystemClock.elapsedRealtime();
        synchronized (this) {
            if (lastRelayParams != null && lastRelayToHead != toHead
                    && now - lastRelayMs < RELAY_ECHO_GAP_MS
                    && Arrays.equals(lastRelayParams, params)) {
                return;
            }
            lastRelayParams = params;
            lastRelayToHead = toHead;
            lastRelayMs = now;
        }
        HardwareDirectManager hw = HardwareDirectManager.get(host.context());
        if (toHead) hw.head().send(TRANSFORM, params);
        else hw.chest().send(TRANSFORM, params);
    }

    private void speakThrottled(String text, boolean hot) {
        final long now = SystemClock.elapsedRealtime();
        synchronized (this) {
            if (hot) {
                if (lastHotHintMs >= 0 && now - lastHotHintMs < HOT_HINT_GAP_MS) return;
                lastHotHintMs = now;
            } else {
                if (lastForbidHintMs >= 0 && now - lastForbidHintMs < FORBID_HINT_GAP_MS) return;
                lastForbidHintMs = now;
            }
        }
        final String t = text;
        async(new Runnable() {
            @Override public void run() {
                TtsCenter tts = host.tts();
                if (tts != null) tts.speakAndroidTts(t, java.util.Locale.TRADITIONAL_CHINESE);
            }
        });
    }

    private void async(Runnable r) {
        try {
            worker.execute(r);
        } catch (Throwable t) {
            Log.w(TAG, "worker rejected", t);
        }
    }
}
