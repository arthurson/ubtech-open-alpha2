package com.open.alpha2;

import android.app.AlarmManager;
import android.content.Context;
import android.util.Log;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 開機對時：讀胸板 RTC → 寫入 Android 系統時間。阻塞，只可喺 worker thread 叫。
 *
 * 改系統時間要特權：priv-app 有 SET_TIME 就行 AlarmManager；
 * 否則試 su。兩樣都冇就只記 log。
 */
final class ChestClockSync {
    private static final String TAG = "ChestClockSync";
    private static final long TOLERANCE_MS = 3000;

    private ChestClockSync() {}

    static void run(Context ctx, ChestQuery chest) {
        byte[] reply = null;
        for (int i = 0; i < 3 && reply == null; i++) reply = chest.queryRtc(1000);
        if (reply == null) {
            Log.w(TAG, "no RTC reply from chest");
            return;
        }
        long target = ChestRtc.parse(reply, reply.length, TimeZone.getDefault());
        if (target < 0) {
            Log.w(TAG, "RTC reply rejected: " + MainActivity.toHex(reply, reply.length));
            return;
        }
        if (isClose(target)) {
            Log.i(TAG, "Android clock already matches chest RTC");
            return;
        }
        Date before = new Date();
        if (setByAlarmManager(ctx, target) || setBySu(target)) {
            Log.i(TAG, "clock set from chest RTC: " + before + " -> " + new Date());
        } else {
            Log.w(TAG, "cannot set clock (need priv-app SET_TIME or su); chest RTC = " + new Date(target));
        }
    }

    private static boolean isClose(long target) {
        return Math.abs(System.currentTimeMillis() - target) <= TOLERANCE_MS;
    }

    private static boolean setByAlarmManager(Context ctx, long target) {
        try {
            ((AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE)).setTime(target);
            return isClose(target);
        } catch (Throwable t) {
            Log.i(TAG, "AlarmManager.setTime unavailable: " + t.getMessage());
            return false;
        }
    }

    private static boolean setBySu(long target) {
        String cmd = "date -s " + new SimpleDateFormat("yyyyMMdd.HHmmss", Locale.US)
                .format(new Date(target)) + "\nexit\n";
        for (String su : new String[] {"/system/xbin/su", "/system/bin/su"}) {
            Process p = null;
            try {
                p = Runtime.getRuntime().exec(su);
                OutputStream os = p.getOutputStream();
                os.write(cmd.getBytes("US-ASCII"));
                os.close();
                final Process proc = p;
                Thread waiter = new Thread() {
                    @Override public void run() {
                        try { proc.waitFor(); } catch (InterruptedException ignored) {}
                    }
                };
                waiter.start();
                waiter.join(3000);
                if (isClose(target)) return true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Throwable t) {
                Log.d(TAG, su + " failed: " + t.getMessage());
            } finally {
                if (p != null) p.destroy();
            }
        }
        return false;
    }
}
