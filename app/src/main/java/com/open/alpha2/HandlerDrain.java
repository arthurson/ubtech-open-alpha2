package com.open.alpha2;

import android.os.Handler;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * AudioController、AudioPlaybackController 與 XiaozhiAudioController 的
 * stop／shutdown 方法共用的「排空並等待」慣用手法：把一個空操作的
 * Runnable 投遞到背景 HandlerThread 的 Handler 上，並阻塞（最長到逾時）
 * 直到它執行。由於 Handler 的佇列是先進先出，這個 Runnable 保證只會在任
 * 何較早投遞的工作（讀取／寫入／擷取迴圈發現其停止旗標並釋放底層
 * AudioRecord／AudioTrack／編碼器）都已完成之後才執行——所以等它返回時，
 * 該釋放已確實完成，呼叫端可安全地立即啟動新的工作階段或對該執行緒呼叫
 * quitSafely()。
 *
 * 在 2026-09 的重複程式碼清理中，由四份幾乎相同的副本（各控制器的麥克風
 * ／喇叭停止路徑）抽出——行為不變，只是直接提煉。
 */
final class HandlerDrain {
    private HandlerDrain() { }

    /** 預設排空超時（之前 5 處各自寫裸 2000，收斂到這裡）。 */
    static final long DEFAULT_TIMEOUT_MS = 2000;

    /** 最多阻塞 {@code timeoutMs}，等待 {@code handler} 上已排入佇列的工作完
     * 成。以重設中斷旗標的方式吞掉 InterruptedException，與原本的呼叫處一致。
     * 若 handler 為 null 則為空操作（回傳 false 並輸出 Log.w）。
     * @return true = 排空成功，false = 超時／被打斷／handler null */
    static boolean awaitQueueDrain(Handler handler, long timeoutMs) {
        if (handler == null) {
            android.util.Log.w("HandlerDrain", "awaitQueueDrain with null handler");
            return false;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        handler.post(new Runnable() {
            @Override
            public void run() {
                latch.countDown();
            }
        });
        try {
            return latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}

