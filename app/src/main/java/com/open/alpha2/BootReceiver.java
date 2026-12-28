package com.open.alpha2;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 裝置開機完成時自動啟動 {@link MainActivity}，使控制面板的 HttpServer
 * 在無人碰觸機器人螢幕／啟動器的情況下，就已啟動並可在
 * http://&lt;robot-ip&gt;:8888/ 連上。
 *
 * 必須是 AndroidManifest.xml 中的靜態 &lt;receiver&gt;（見該處的註解）——
 * 在它至少觸發一次之前，沒有任何執行中的程序可以持有動態註冊。
 *
 * 此處必須使用 FLAG_ACTIVITY_NEW_TASK：BroadcastReceiver 的 Context 沒有
 * 既有的任務／返回堆疊可放置 Activity，因此在沒有 NEW_TASK 的情況下啟動，
 * 在某些 OS 版本上會拋出「startActivity() must be called from a Context」，
 * 而在其他版本上則會無聲地失敗、實際上沒有拉起任何視窗。
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "BootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }
        Log.i(TAG, "Boot completed - launching MainActivity");
        // 新開機清除上一個 session 嘅關機中標記，確保開機站姿正常執行。
        PowerControl.clearShutdownInProgress(context);
        Intent launch = new Intent(context, MainActivity.class);
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(launch);
        } catch (Exception e) {
            // 某些 OEM／啟動器設定即使在開機時也限制從背景啟動 Activity；記錄日誌並
            // 放棄，而不是讓接收器崩潰。
            Log.e(TAG, "Failed to auto-start MainActivity on boot", e);
        }
    }
}
