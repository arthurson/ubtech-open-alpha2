package com.open.alpha2;

import android.content.Context;
import android.media.AudioManager;
import android.util.Log;

import java.util.Map;

/**
 * 系統鈴聲層：RingtoneManager 查表 + STREAM_MUSIC MediaPlayer 播放。
 */
public final class RingtoneCenter {
    private static final String TAG = "RingtoneCenter";

    private final Context appContext;

    private static final String STOP_CUE_RINGTONE_TITLE = "Proxima";
    private android.net.Uri stopCueUri; // 延遲解析，首次查找後快取
    private boolean stopCueLookupDone = false;
    // 相機快門提示音（在機器人自己的喇叭而非瀏覽器上播放）——見 takePhoto()／
    // HttpServer 的「camera/shutter_sound」。「Sirrah」是 Android 內建的系統
    // 鈴聲標題，與上方 Proxima 停止提示音採用同樣的延遲、依標題快取的方式比
    // 對。
    private static final String SHUTTER_CUE_RINGTONE_TITLE = "Sirrah";
    private android.net.Uri shutterCueUri;
    private boolean shutterCueLookupDone = false;

    // PIR alert cue - "Heaven" 是 Android 內建系統鈴聲標題, 和 STOP_CUE/SHUTTER_CUE
    // 一樣做法（依標題延遲查找，快取那個 content:// Uri）。播放時機見
    // MainActivity.registerAlpha2PirAlertListener() - alpha2_pir_state broadcast
    // (RobotEventReceiver.java) 一到 triggered=true 就立刻播, triggered=false 立刻停
    // (跟 sonar 的 purple LED 一樣, 不等整首歌播完)。
    private static final String PIR_ALERT_RINGTONE_TITLE = "Heaven";
    private android.net.Uri pirAlertUri;
    private boolean pirAlertLookupDone = false;

    public RingtoneCenter(Context context) {
        this.appContext = context.getApplicationContext();
    }

    /**
     * 播放「Proxima」系統鈴聲作為「停止」提示音，使用 STREAM_MUSIC，使其音量
     * 跟隨 +/- 所控制的同一個媒體音量——而不是普通 Ringtone.play() 會改為跟隨
     * 的通知／鈴聲音量。
     *
     * Ringtone／RingtoneManager.getRingtone() 一律在鈴聲自己的串流類型上播放
     * （TYPE_NOTIFICATION -> STREAM_NOTIFICATION），這無法被覆寫——因此這裡透
     * 過 RingtoneManager 將「Proxima」解析為 content:// Uri（依標題比對，因
     * 為那是指名某個特定內建系統音效唯一穩定的方式），在第一次查找後快取，並
     * 改以普通 MediaPlayer 搭配 setAudioStreamType(STREAM_MUSIC) 播放該 Uri，
     * 這樣才會跟隨我們所設定的串流。
     */
    public void playStopCue() {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return; // 低電量鎖
        if (!stopCueLookupDone) {
            stopCueUri = findRingtoneByTitle(STOP_CUE_RINGTONE_TITLE);
            stopCueLookupDone = true;
            if (stopCueUri == null) {
                Log.w(TAG, "Could not find a system ringtone titled \"" + STOP_CUE_RINGTONE_TITLE
                        + "\" - stop cue will be skipped");
            }
        }
        playRingtoneUri(stopCueUri);
    }

    /**
     * 播放「Sirrah」系統鈴聲作為相機快門提示音，從機器人自己的喇叭發出（此
     * Activity 執行於機器人的機載 Android 系統上，而不是控制它的手機／瀏覽器
     * ——見 robotpanel 的 README），而不是在瀏覽器中合成音效。與上方
     * playStopCue()／STOP_CUE_RINGTONE_TITLE 相同的「依標題延遲查找再快取」
     * 做法——標題是跨裝置／Android 版本指名某個特定內建系統音效唯一穩定的方式。
     */
    public void playShutterCue() {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return; // 低電量鎖
        if (!shutterCueLookupDone) {
            shutterCueUri = findRingtoneByTitle(SHUTTER_CUE_RINGTONE_TITLE);
            shutterCueLookupDone = true;
            if (shutterCueUri == null) {
                Log.w(TAG, "Could not find a system ringtone titled \"" + SHUTTER_CUE_RINGTONE_TITLE
                        + "\" - shutter cue will be skipped");
            }
        }
        playRingtoneUri(shutterCueUri);
    }

    /** 播放「Heaven」系統鈴聲作為 PIR 觸發警示——與 playStopCue()／
     * playShutterCue() 同樣採用延遲依標題查找再快取的方式（為何用標題查找，
     * 並透過 playRingtoneUri() 走 STREAM_MUSIC，而不是單純的 Ringtone.play()，
     * 見 playStopCue() 的 javadoc）。 */
    public void playPirAlertCue() {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return; // 低電量鎖
        if (!pirAlertLookupDone) {
            pirAlertUri = findRingtoneByTitle(PIR_ALERT_RINGTONE_TITLE);
            pirAlertLookupDone = true;
            if (pirAlertUri == null) {
                Log.w(TAG, "Could not find a system ringtone titled \"" + PIR_ALERT_RINGTONE_TITLE
                        + "\" - PIR alert cue will be skipped");
            }
        }
        playRingtoneUri(pirAlertUri);
    }

    // 共用播放器：記住「目前正在播放的那個」MediaPlayer, 每次開新的之前先停掉舊的。
    private android.media.MediaPlayer currentRingtonePlayer;

    /** 共用播放：STREAM_MUSIC（為何不用單純的 Ringtone.play()，見
     * playStopCue() 的 javadoc）。開始新鈴聲之前，會先停止／釋放先前正在播放
     * 的任何鈴聲，並保留一個參照，使 audio/ringtones/stop（或下一次呼叫此方
     * 法）可以提前打斷它，而不是只能讓它播到結束。若 uri 為 null（標題查找在
     * 此裝置上一無所獲）則靜默地不做任何事。 */
    public synchronized void playRingtoneUri(android.net.Uri uri) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return; // 低電量鎖
        stopRingtonePlaybackLocked();
        if (uri == null) {
            return;
        }
        try {
            android.media.MediaPlayer player = MediaPlayerUtil.create(appContext);
            player.setAudioStreamType(AudioManager.STREAM_MUSIC);
            player.setDataSource(appContext, uri);
            player.setOnPreparedListener(android.media.MediaPlayer::start);
            player.setOnCompletionListener(mp -> {
                synchronized (RingtoneCenter.this) {
                    releaseDonePlayerLocked(mp);
                }
            });
            player.setOnErrorListener((mp, what, extra) -> {
                synchronized (RingtoneCenter.this) {
                    releaseDonePlayerLocked(mp);
                }
                return true;
            });
            currentRingtonePlayer = player;
            player.prepareAsync(); // 不要阻塞主執行緒；就緒後啟動
        } catch (Exception e) {
            Log.w(TAG, "Failed to play ringtone cue " + uri, e);
        }
    }

    /** 停止目前正在播放的任何鈴聲／通知音效 MediaPlayer（若有）並釋放它。在沒
     * 有任何播放時呼叫也安全——只是空操作。必須持有與 playRingtoneUri() 相同
     * 的鎖，使 stop() 永遠不會與並行的 start() 競爭；已經處於
     * `synchronized(this)` 區塊內的呼叫端（即 playRingtoneUri() 本身）應改呼
     * 叫 *Locked 變體，而不是重新進入。 */
    public synchronized void stopRingtonePlayback() {
        stopRingtonePlaybackLocked();
    }

    private void stopRingtonePlaybackLocked() {
        MediaPlayerUtil.release(currentRingtonePlayer);
        currentRingtonePlayer = null;
    }

    /** OnCompletion/OnError 共用：release 播完／出錯那部 player，是 current 先清掉
     *  （之前兩個 listener 內逐字一樣；裸 release——completed/errored state 不合 stop）。 */
    private void releaseDonePlayerLocked(android.media.MediaPlayer mp) {
        MediaPlayerUtil.release(mp);
        if (currentRingtonePlayer == mp) {
            currentRingtonePlayer = null;
        }
    }

    // RingtoneManager.getCursor() 每次取得的是*同一個*底層 cursor, 不應該由
    // 使用者自己 close() —— 它的生命週期本身是跟著 RingtoneManager instance
    // 走的, 如果沒有用 RingtoneManager(Activity) 這個會自動與 activity 生命週期綁定
    // 的 constructor (這裡用的是 RingtoneManager(Context), 沒有自動綁定), 就要自己
    // 保住這個 RingtoneManager instance, 不要用完即丟, 否則底層的 cursor 沒人釋放,
    // 一直洩漏 (實測 logcat 看到 CursorWindowAllocationException, # Open Cursors
    // 累積到 991 個, 就是這個 bug 導致的)。修法: 用 rmType (TYPE_RINGTONE /
    // TYPE_NOTIFICATION) 做 key, 快取住那兩個 RingtoneManager instance,
    // 整個 app 生命週期裡只 new 一次, 之後所有呼叫都取快取的那個來重用
    // (RingtoneManager.getCursor() 內部自己會 requery(), 不需要我們手動 refresh)。
    private final java.util.Map<Integer, android.media.RingtoneManager> ringtoneManagerCache = new java.util.HashMap<>();

    private synchronized android.media.RingtoneManager getCachedRingtoneManager(int rmType) {
        android.media.RingtoneManager cached = ringtoneManagerCache.get(rmType);
        if (cached != null) return cached;
        android.media.RingtoneManager manager = new android.media.RingtoneManager(appContext);
        manager.setType(rmType);
        ringtoneManagerCache.put(rmType, manager);
        return manager;
    }

    /** 掃描 RingtoneManager 所知的每個鈴聲（通知音效＋鈴聲），尋找標題完全相
     * 符（不分大小寫）的項目，回傳其 Uri；若都不符合則回傳 null。標題是指名
     * 某個特定內建系統音效唯一穩定的方式——資源 ID／檔案路徑會因 OEM 與
     * Android 版本而異。 */
    private android.net.Uri findRingtoneByTitle(String title) {
        return findRingtoneByTitle(title, android.media.RingtoneManager.TYPE_ALL);
    }

    /** 與 findRingtoneByTitle(String) 相同，但限定於單一 RingtoneManager 類型
     * （TYPE_RINGTONE／TYPE_NOTIFICATION）——供
     * 「audio/ringtones/play_by_title」使用，使電話鈴聲的查找絕不會意外比對
     * 到恰好同標題的通知音效（反之亦然）。使用 getCachedRingtoneManager()
     * （見其 javadoc），而不是每次呼叫都 `new RingtoneManager(this)`——先前每
     * 次呼叫都建立新實例，會在每次執行時洩漏一個 Cursor，因為沒有任何東西會
     * 釋放它（Android 的 RingtoneManager 本身沒有可呼叫的 close()／release()）。 */
    private android.net.Uri findRingtoneByTitle(String title, int rmType) {
        android.media.RingtoneManager manager = getCachedRingtoneManager(rmType);
        android.database.Cursor cursor = manager.getCursor();
        int position = 0;
        while (cursor.moveToNext()) {
            String candidateTitle = cursor.getString(android.media.RingtoneManager.TITLE_COLUMN_INDEX);
            if (title.equalsIgnoreCase(candidateTitle)) {
                // getRingtoneUri() 接收的是 cursor 的「位置」（此 RingtoneManager 結果集
                // 內從 0 起算的列索引），而不是原始的內容提供者 id——Cursor 沒有 getUri()；
                // 這是對此的正確 API。
                return manager.getRingtoneUri(position);
            }
            position++;
        }
        return null;
    }

    // -- HTTP endpoints (handleApi 轉調，參數校驗照舊經 ApiValidator) ----------

    // -- 系統鈴聲／通知音效：列出 Android 所知的所有鈴聲（透過
    // RingtoneManager，與上方 findRingtoneByTitle() 以名稱查找「Proxima」／
    // 「Sirrah」所用的機制相同），並編成有編號的清單，讓 Blockly 頁面無需寫
    // 死標題即可提供下拉選單，因為標題會因 OEM／Android 版本而異。「list」回
    // 傳標題與類型；「play」接收編號索引，並透過與 playRingtoneUri() 相同的
    // STREAM_MUSIC MediaPlayer 路徑播放（因此跟隨媒體音量滑桿，而非另外的鈴
    // 聲／通知音量）。-------------------
    public HttpServer.ApiResponse ringtonesList(Map<String, String> query) {
        String type = ApiValidator.optionalRingtoneType(query);
        int rmType = "notification".equals(type)
                ? android.media.RingtoneManager.TYPE_NOTIFICATION
                : android.media.RingtoneManager.TYPE_RINGTONE;
        // 改用 getCachedRingtoneManager()（防 cursor 洩漏）。
        android.media.RingtoneManager manager = getCachedRingtoneManager(rmType);
        android.database.Cursor cursor = manager.getCursor();
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"type\":\"" + MainActivity.jsonSafe(type) + "\",\"sounds\":[");
        int position = 0;
        boolean first = true;
        while (cursor.moveToNext()) {
            String title = cursor.getString(android.media.RingtoneManager.TITLE_COLUMN_INDEX);
            if (!first) sb.append(",");
            first = false;
            sb.append("{\"index\":").append(position).append(",\"title\":\"")
                    .append(MainActivity.jsonSafe(title == null ? "" : title)).append("\"}");
            position++;
        }
        sb.append("]}");
        return HttpServer.ApiResponse.ok(sb.toString());
    }

    public HttpServer.ApiResponse ringtonesPlay(Map<String, String> query) {
        String type = ApiValidator.optionalRingtoneType(query);
        int index = ApiValidator.requireInt(query, "index");
        int rmType = "notification".equals(type)
                ? android.media.RingtoneManager.TYPE_NOTIFICATION
                : android.media.RingtoneManager.TYPE_RINGTONE;
        // 同上, 改用 cached manager。
        android.media.RingtoneManager manager = getCachedRingtoneManager(rmType);
        android.net.Uri uri;
        try {
            uri = manager.getRingtoneUri(index);
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"invalid index\"}");
        }
        if (uri == null) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"sound not found\"}");
        }
        playRingtoneUri(uri);
        return HttpServer.ApiResponse.okTrue();
    }

    // 用 title 查找鈴聲, 不再用 audio/ringtones/list 的 numbered
    // index (cursor position 不保證跨機一致)。Blockly 頁面內嵌靜態 title 清單,
    // (由實機 adb content query 執行一次抓回來, 見 blockly-actions-data.js
    // 旁邊的 blockly-ringtone-data.js), 選了 title 直接送這個 API, 沿用
    // findRingtoneByTitle() 這個已經被 playStopCue()/playShutterCue() 使用、
    // 驗證過穩健的「查 title 轉 Uri」機制, 完全不用理會 index 排序這個問題。
    public HttpServer.ApiResponse ringtonesPlayByTitle(Map<String, String> query) {
        String type = ApiValidator.optionalRingtoneType(query);
        String title = ApiValidator.require(query, "title");
        int rmType = "notification".equals(type)
                ? android.media.RingtoneManager.TYPE_NOTIFICATION
                : android.media.RingtoneManager.TYPE_RINGTONE;
        android.net.Uri uri = findRingtoneByTitle(title, rmType);
        if (uri == null) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"sound not found\"}");
        }
        playRingtoneUri(uri);
        return HttpServer.ApiResponse.okTrue();
    }

    // 停止目前正在播放的系統鈴聲/通知聲 (play / play_by_title 兩個
    // endpoint 播放的那個), 對應 Blockly「範例 5」的「停止播放」按鈕。
    public HttpServer.ApiResponse ringtonesStop() {
        stopRingtonePlayback();
        return HttpServer.ApiResponse.okTrue();
    }

    /** GamepadCenter 分表鈴聲共用：type phone／notification 分表找，
     *  null／其他即全表找（舊式 ring: 相容）。找不到回 false。任意線程可調。 */
    public synchronized boolean playRingtoneNow(String type, String title) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return false; // 低電量鎖
        if (title == null || title.trim().isEmpty()) return false;
        int rmType;
        if ("phone".equals(type)) {
            rmType = android.media.RingtoneManager.TYPE_RINGTONE;
        } else if ("notification".equals(type)) {
            rmType = android.media.RingtoneManager.TYPE_NOTIFICATION;
        } else {
            rmType = android.media.RingtoneManager.TYPE_ALL;
        }
        android.net.Uri uri;
        try {
            uri = findRingtoneByTitle(title.trim(), rmType);
        } catch (Exception e) {
            Log.w(TAG, "playRingtoneNow lookup failed", e);
            return false;
        }
        if (uri == null) return false;
        playRingtoneUri(uri);
        return true;
    }

    /** GamepadCenter 映射共用：播系統預設電話鈴聲（TYPE_RINGTONE default；
     *  無即 false）。任意線程可調。 */
    public synchronized boolean playDefaultPhoneRingtoneNow() {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return false; // 低電量鎖
        try {
            android.net.Uri uri = android.media.RingtoneManager.getDefaultUri(
                    android.media.RingtoneManager.TYPE_RINGTONE);
            if (uri == null) return false;
            playRingtoneUri(uri);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "playDefaultPhoneRingtoneNow failed", e);
            return false;
        }
    }

    /** GamepadCenter ring_random 共用：隨機播一首系統鈴聲（TYPE_RINGTONE 表；
     *  無聲回 false）。任意線程可調。 */
    public synchronized boolean playRandomRingtoneNow() {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return false; // 低電量鎖
        try {
            android.media.RingtoneManager manager =
                    getCachedRingtoneManager(android.media.RingtoneManager.TYPE_RINGTONE);
            android.database.Cursor cursor = manager.getCursor();
            int count = 0;
            try {
                count = cursor.getCount();
            } catch (Throwable ignored) {
            }
            if (count <= 0) return false;
            android.net.Uri uri;
            try {
                uri = manager.getRingtoneUri(new java.util.Random().nextInt(count));
            } catch (Exception e) {
                return false;
            }
            if (uri == null) return false;
            playRingtoneUri(uri);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "playRandomRingtoneNow failed", t);
            return false;
        }
    }
}

