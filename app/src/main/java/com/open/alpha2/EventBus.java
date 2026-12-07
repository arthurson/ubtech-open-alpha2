package com.open.alpha2;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * 極簡的程序內發布／訂閱。每個機器人事件（頭部按鍵、語音回呼、動作生命週
 * 期、喚醒、手勢……）都在此以單行類 JSON 的形式發布；WebSocketServer 訂閱
 * 後，將其扇出給每個已連線的瀏覽器分頁。
 *
 * 沒有第三方相依——只用 java.util.concurrent，符合 SDK 自己「僅限 Android
 * 框架＋JDK」的規則。
 */
public final class EventBus {

    /** 由任何想要即時接收事件串流的對象實作（例如每個 WebSocket 連線）。 */
    public interface Listener {
        void onEvent(String line);
    }

    private static final EventBus INSTANCE = new EventBus();
    private static final SimpleDateFormat TIME_FMT =
            new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private final Set<Listener> listeners = new CopyOnWriteArraySet<>();

    private EventBus() {
    }

    public static EventBus get() {
        return INSTANCE;
    }

    public void subscribe(Listener l) {
        listeners.add(l);
    }

    public void unsubscribe(Listener l) {
        listeners.remove(l);
    }

    /** 目前登記中的 listener 數量 - 純粹給 WebSocketServer 印 log 用來核實
     *  殭屍 connection 有沒有成功被 unsubscribe (見 WebSocketServer.handleUpgrade()
     *  的 idle-timeout comment)。 */
    public int listenerCount() {
        return listeners.size();
    }

    private final java.util.concurrent.atomic.AtomicLong lastListenerCountLogMs =
            new java.util.concurrent.atomic.AtomicLong(0);

    /**
     * 將 {"type":"<type>","time":"<HH:mm:ss.SSS>","data":<dataJson>} 發布給
     * 每位訂閱者。dataJson 必須已是有效的 JSON（物件、字串或字面值）。
     */
    public void publish(String type, String dataJson) {
        String time;
        synchronized (TIME_FMT) {
            time = TIME_FMT.format(new Date());
        }
        // 限制頻率（約每 2 秒一次）：在沒有任何監聽者時 publish() 觸發是無聲的，
        // 從呼叫端看來與成功完全一樣（沒有例外、沒有日誌）——這是分辨「感測器／來
        // 源沒有觸發」與「沒有人訂閱收聽」（例如沒有任何 WebSocket 連線真正完成
        // 握手，即使其他連線上的 HTTP API 呼叫都成功）最有用的一行。
        long now = System.currentTimeMillis();
        // 原子 take，避免重複 log。
        long last = lastListenerCountLogMs.get();
        if (now - last > 2000
                && lastListenerCountLogMs.compareAndSet(last, now)) {
            android.util.Log.i("EventBus", "publish(" + type + ") - " + listeners.size() + " listener(s) subscribed");
        }
        String line = "{\"type\":" + JsonUtil.quote(type) + ",\"time\":" + JsonUtil.quote(time)
                + ",\"data\":" + dataJson + "}";
        for (Listener l : listeners) {
            try {
                l.onEvent(line);
            } catch (Throwable t) {
                // 單一個有問題的訂閱者不得破壞其他訂閱者（Error 都接，
                // 不是一個壞 listener 掟 Error 會斷後面成串）。
                android.util.Log.d("EventBus", "bad listener", t);
            }
        }
    }
}

