package com.open.alpha2;

import android.content.Context;
import android.util.Log;

import com.ubtechinc.alpha.hardware.HardwareDirectManager;

import java.util.Map;

/**
 * 省電模式／關機（面板 Status tab 兩個掣）。經胸板／頭板串口發命令，不用 Android
 * broadcast（舊 misc/power_save 就係發 broadcast 俾已不存在嘅 alpha2services，假活，已移除）。
 *
 * <p>⚠ 兩個命令都未經真機證實（repo 只有 RobotWire.CHEST_POWER_SAVE=0x40 同頭板
 * 0x16 HEAD_SHUTDOWN 嘅名字，冇 payload 記錄），所以：
 * <ul>
 * <li>power_save：胸板 0x40，payload [on?1:0]（按 PIR／mute LED 慣例估）。</li>
 * <li>power_off：預設頭板 0x16 無 payload；reboot：預設頭板 0x21 無 payload
 *     （Android 層 reboot 冇 REBOOT 權限，實機驗證永遠 SecurityException，所以走串口）。
 *     兩者 target／cmd／param 都可由 query 覆寫，方便真機試唔同組合而唔使重 build APK。</li>
 * </ul>
 * 回應帶返實際發出嘅 target／cmd／param；ok 只代表「幀已寫入串口」，唔代表機器真係進咗
 * 省電或者斷電。
 */
final class PowerControl {
    private static final String TAG = "PowerControl";
    private static final int POWER_OFF_DEFAULT_CMD = 0x16;   // HEAD_SHUTDOWN（頭部關機）
    private static final int REBOOT_DEFAULT_CMD = 0x21;      // HEADER_SYSTEM_REBOOT（頭部重開機）
    private static final int PARAM_MAX_BYTES = 16;

    private PowerControl() {}

    static HttpServer.ApiResponse powerSaveResponse(Context ctx, Map<String, String> query) {
        boolean on = ApiValidator.requireBoolean(query, "on");
        boolean sent = HardwareDirectManager.get(ctx).chest().sendPowerSave(on);
        Log.i(TAG, "power_save on=" + on + " chest cmd 0x40 -> " + sent);
        return result(sent, "chest", 0x40, new byte[]{(byte) (on ? 1 : 0)});
    }

    static HttpServer.ApiResponse powerOffResponse(Context ctx, Map<String, String> query) {
        return experimentalSend(ctx, query, "power_off", POWER_OFF_DEFAULT_CMD);
    }

    /** 重開機：預設頭板 0x21（HEADER_SYSTEM_REBOOT）。Android 層 reboot 冇 REBOOT 權限，唔可行。 */
    static HttpServer.ApiResponse rebootResponse(Context ctx, Map<String, String> query) {
        return experimentalSend(ctx, query, "reboot", REBOOT_DEFAULT_CMD);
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
