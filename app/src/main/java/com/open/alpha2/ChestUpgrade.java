package com.open.alpha2;

import android.content.Context;
import android.os.BatteryManager;
import android.util.Log;

import com.ubtechinc.alpha.hardware.HardwareDirectManager;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import java.util.Map;

/**
 * 胸口固件升級 (48/49/50 協議，逐 byte 對過官方 upgrade APK 反彙編：
 * EmbeddedModelUpgradeTask sendData/sendPageData/getCommandParam/sendUpgradeEnd
 *＋Alpha2SerialProtocol parseData/toByteBuffer＋handlePacket，不再是估)。
 *
 * 胸串口經 appContext 拿 HardwareDirectManager；
 * 查詢側 latch 共用 ChestQuery (升級開始前要一起清)。
 * 進度經 EventBus chest_upgrade_progress / chest_upgrade_done 發布，
 * 前端輪詢 chest/upgrade/status。另帶 chest/page 調試讀頁
 * (chestPageResponse)——讀同一個升級鏡像檔。
 */
public final class ChestUpgrade {
    private static final String TAG = "ChestUpgrade";

    /** 升級用固件檔（上載／燒錄同一路徑，見 handleChestUpload／startChestUpgradeFrom）。 */
    public static final String FIRMWARE_PATH = "/sdcard/AlphaII_CHEST_kernel.bin";
    /** 完整 flash 鏡像大小（256KB，含 bootloader）。app staging 更新只寫 app 區、不會更新 bootloader，
     *  所以這種鏡像一律拒收；常量只用來識別並給出明確錯誤訊息。 */
    public static final long FIRMWARE_SIZE = 262144L;
    /** V352 staging app-update 小鏡像上限（0x0801F000..0x0803B000 共 0x1C000＝114688 bytes；此值或以下走 staging 更新，超限 MCU 經 48 回覆拒收）。 */
    public static final long FIRMWARE_SMALL_MAX = 0x1C000L;
    public static final int PAGE_SIZE = 128;

    /** 合法固件大小：app 小鏡像 1..114688 bytes，毋須 4 的倍數（原廠 V352 固件本身就是 108,314 bytes）。
     *  V352 胸板端：MD5 按每頁實際長度計；flash 逐 word 寫入，末頁不足 4 bytes 時寫指標向上取整，
     *  END 由該指標向前看 24 bytes 找 ChestLar2s。256KB 全鏡像含 bootloader，staging 更新吃不到，不收。 */
    public static boolean isAcceptedFirmwareSize(long len) {
        return len > 0 && len <= FIRMWARE_SMALL_MAX;
    }

    /** 固件大小不合時的明確原因（null＝合法）。上載與升級啟動共用。 */
    public static String firmwareSizeError(long len) {
        if (isAcceptedFirmwareSize(len)) return null;
        if (len == FIRMWARE_SIZE) {
            return "256KB full image contains the bootloader; app update cannot flash it. "
                + "Use the app-only small image (1.." + FIRMWARE_SMALL_MAX + " bytes, ending with the ChestLar2s tag)";
        }
        return "bad firmware size (" + len + " bytes), need 1.." + FIRMWARE_SMALL_MAX + " bytes (app-only small image)";
    }

    // 胸口升級狀態 (48/49/50 協議，見 ag_chess/com/ubtechinc/h/a/a$b.java)
    // 單例升級線程，升級中 chestUpgradeInProgress=true，進度 0-100，前端經 EventBus chest_upgrade_progress / chest_upgrade_done 輪詢
    private volatile boolean chestUpgradeInProgress = false;
    private volatile int chestUpgradeProgress = 0;
    private volatile int chestUpgradeTotalPages = 0;
    private volatile int chestUpgradeCurrentPage = 0;
    private volatile String chestUpgradeStatus = "idle";
    private volatile CountDownLatch chestUpgradeLatch;
    private volatile byte chestUpgradeExpectedCmd = 0;
    private volatile int chestUpgradeExpectedIndex = -1;
    private volatile int chestUpgradeAckStatus = -1;
    private volatile Thread chestUpgradeThread;
    /** 會話 index（官方 getUnusedIndex 同款：1..127 滾動，0 永不用；回覆按 index 配對）。 */
    private int upgradeIndex = 0;
    private volatile boolean upgradeFirstReplyLogged = false;

    private synchronized int nextUpgradeIndex() {
        upgradeIndex++;
        if (upgradeIndex < 1 || upgradeIndex > 127) upgradeIndex = 1;
        return upgradeIndex;
    }

    private final Context appContext;
    private final ChestQuery chestQuery;

    public ChestUpgrade(Context context, ChestQuery chestQuery) {
        this.appContext = context.getApplicationContext();
        this.chestQuery = chestQuery;
    }

    /** 升級線程是否進行中（ApiDispatcher 擋電池升級同時啟動用）。 */
    public boolean isInProgress() {
        return chestUpgradeInProgress;
    }

    /** 委派給 ChestQuery.chestReady()。 */
    private boolean chestReady() {
        return chestQuery.chestReady();
    }

    /**
     * 認領升級 ACK 幀 (48/49/50)，由 MainActivity.onDirectChestFrame 最優先調用
     * (升級 ACK > UUID latch > 版本 latch，順序不變)。
     * 官方語義（upgrade APK handlePacket＋findTargetPacket＋sendCommand 反彙編實證）：
     * 回覆 [ID INDEX CMD PARAM...]，配對要 (id,cmd,index) 三元齊（INDEX 是 1..127
     * 請求 tag，不是頁號）；PARAM[0]==0 才是接受（!=0 即拒收，官方自動重發——與
     * servo/cmd13 那套 [cmd 00 ...]=OK 一致，我們舊 code 這裡本來就對，不必改）。
     * 上次假 success 的真正根因：請求誤用 ID=5／INDEX=0（05 00 LAP 頭）行了 LAP
     * parser＋END status 沒有驗——現在請求行回 ID=1＋滾動 INDEX，回覆嚴格配對，
     * 不對一律不認帳（大聲超時失敗，好過靜靜報 success）。
     * @param frame 完整原始幀（取 ID／回聲 index／status 用；MainActivity 原樣傳入，這裡不動解析區）
     * @param payload 已剝頭 payload（短式判 cmd 用）
     * @return true = 已認領／已消耗 (調用方應直接 return；不對配對都照吞，不要漏落 ChestQuery 誤吞）。
     */
    public boolean onAckFrame(byte[] frame, byte[] payload, int plen) {
        // local copy + null-check（abort 會置 null，check-then 用 race 會 NPE）。
        java.util.concurrent.CountDownLatch latch = chestUpgradeLatch;
        if (latch == null || latch.getCount() <= 0) return false;
        // 官方幀優先：由原始幀直接解析（不經 stripSerialFrame——它不懂 ID=01 長式，
        // 會將升級回覆誤判做短式，payload[0] 變 0x01 什麼都認不到）。
        int[] reply = parseUpgradeReply(frame);
        if (reply != null) {
            if (reply[0] != 48 && reply[0] != 49 && reply[0] != 50) return false;
            // 48/49/50 一律消耗（不要漏落 ChestQuery 版本 fallback 誤吞）；是否正在等那個另計。
            if (reply[0] != (chestUpgradeExpectedCmd & 0xFF)
                    || reply[3] != 1
                    || reply[1] != chestUpgradeExpectedIndex) {
                Log.w(TAG, "chest upgrade ack mismatch want(cmd=" + (chestUpgradeExpectedCmd & 0xFF)
                        + ",id=1,index=" + chestUpgradeExpectedIndex + ") got(cmd=" + reply[0]
                        + ",id=" + reply[3] + ",index=" + reply[1] + ",status=" + reply[2] + ") (consumed)");
                return true;
            }
            chestUpgradeAckStatus = reply[2];
            // 診斷用：START／END／首個 page 回覆印原文（驗 ID／INDEX 回聲形狀，落機對官方用；平時不洗版）。
            if (reply[0] == 48 || reply[0] == 50 || !upgradeFirstReplyLogged) {
                upgradeFirstReplyLogged = true;
                Log.i(TAG, "chest upgrade ack cmd=" + reply[0] + " id=" + reply[3] + " index=" + reply[1]
                        + " status=" + reply[2] + " raw=" + MainActivity.toHex(frame, frame.length));
            }
            latch.countDown();
            return true;
        }
        // 後備：非長式幀先用已剝頭 payload 判 cmd；48/49/50 照消耗但不認帳
        //（短式本無 index，認不到回聲；等超時大聲失敗，好過靜認錯）。
        if (plen < 1) return false;
        byte cmd = payload[0];
        if (cmd != 48 && cmd != 49 && cmd != 50) return false;
        Log.w(TAG, "chest upgrade ack non-long-form cmd=" + (cmd & 0xFF) + " (consumed, no credit)");
        return true;
    }

    /** 由原始幀解析官方升級回覆 [ID INDEX CMD PARAM...]，回 {cmd, index, status, id}
     *  （status＝首 param byte，無 param 即 0＝接受；官方 param==null 照收）。
     *  不是完整長式幀回 null。 */
    private static int[] parseUpgradeReply(byte[] frame) {
        if (frame == null) return null;
        int n = frame.length;
        for (int i = 0; i + 5 < n; i++) {
            if ((frame[i] & 0xFF) == 0xF8 && (frame[i + 1] & 0xFF) == 0x8F) {
                int len = frame[i + 2] & 0xFF;
                if (i + len + 1 > n) continue; // 不是完整幀，試下一個 F8 8F
                if (frame[i + len] != (byte) 0xED) continue; // 尾錯，不是長式
                int plen = len - 7;
                if (plen < 0) continue;
                int id = frame[i + 3] & 0xFF;
                int index = frame[i + 4] & 0xFF;
                int cmd = frame[i + 5] & 0xFF;
                int status = (plen >= 1) ? (frame[i + 6] & 0xFF) : 0;
                return new int[]{cmd, index, status, id};
            }
        }
        return null;
    }

    private int getBatteryPercentForUpgrade() {
        try {
            android.content.IntentFilter f = new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED);
            android.content.Intent b = appContext.registerReceiver(null, f);
            if (b == null) return -1;
            int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            int status = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;
            if (level < 0 || scale <= 0) return charging ? 100 : -1;
            // 正在充電都要看實際電量（升級途中拔電掉電即變磚）；電量讀不到先當 100% 放行。
            return (level * 100) / scale;
        } catch (Exception e) { return -1; }
    }

    private boolean isPowerEnoughForUpgrade() {
        int pct = getBatteryPercentForUpgrade();
        return pct < 0 || pct >= 50; // 未知時放行，已知需 >=50，與 AlphaMainSeviceImpl.java:13 MIN_UPDATE_POWER 一致
    }

    private byte[] md5OfFile(java.io.File file) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
        try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        return md.digest();
    }

    private boolean waitForChestAck(byte expectedCmd, int expectedIndex, long timeoutMs) {
        chestUpgradeExpectedCmd = expectedCmd;
        chestUpgradeExpectedIndex = expectedIndex;
        chestUpgradeAckStatus = -1;
        CountDownLatch latch = new CountDownLatch(1);
        chestUpgradeLatch = latch;
        try {
            boolean ok = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            // 不是自己這代 latch（abort/retry 清過）即不要再行，
            // 回 false 等上層 throw 退出（不是 abort 早醒會當成功繼續燒）。
            if (chestUpgradeLatch != latch) return false;
            if (!ok) {
                byte[] lastVer = chestQuery.getLastVersionRaw();
                Log.w(TAG, "chest upgrade ack timeout cmd=" + expectedCmd + " raw=" + (lastVer!=null?MainActivity.toHex(lastVer,lastVer.length):"null"));
                // 超時後印最近一次 chest_rcv 原始幀以便診斷 170 頁這類數據校驗失敗
                return false;
            }
            if (expectedCmd == 48 && chestUpgradeAckStatus != 0) {
                Log.w(TAG, "chest START rejected status=" + chestUpgradeAckStatus + " (V352 staging accepts <= 114688 bytes)");
                return false;
            }
            if (expectedCmd == 49 && chestUpgradeAckStatus != 0) {
                Log.w(TAG, "chest page ack status=" + chestUpgradeAckStatus + " (page data may be rejected, check offset " + (chestUpgradeCurrentPage*128) + ")");
                return false;
            }
            if (expectedCmd == 50 && chestUpgradeAckStatus != 0) {
                Log.w(TAG, "chest END rejected status=" + chestUpgradeAckStatus + " (md5/apply failed: bytes staged but NOT applied)");
                return false;
            }
            return true;
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        finally { chestUpgradeLatch = null; }
    }

    private void resetState() {
        try {
            chestUpgradeLatch = null;
            chestQuery.reset();
            Thread.sleep(400);
        } catch (Exception ignored) {}
    }

    /** 中止升級 (chest/upgrade/abort)：清狀態 + 標 aborted，和以前三行 inline 一致。 */
    public synchronized void abort() {
        // countDown 叫醒 waitForChestAck（否則等足整個 timeout 先醒，中止不即時）。
        java.util.concurrent.CountDownLatch latch = chestUpgradeLatch;
        chestUpgradeLatch = null;
        if (latch != null) {
            while (latch.getCount() > 0) latch.countDown();
        }
        resetState();
        chestUpgradeInProgress = false;
        chestUpgradeStatus = "aborted";
    }

    /** 真正升級線程：48(4B 長度)->49*N頁([長度16]+128B)->50(16B MD5)，ID=1＋INDEX 1..127 滾動，
     *  回覆 status==0 先接受（官方 upgrade APK 反彙編同款）；加入重啟後首頁即失敗的復位。
     *  固件側機制（V352 靜態分析實證）：48 擦暫存區 0x0801F000（上限 0x1C000，拒收回 1/2）；
     *  49 逐 word 寫入＋讀回驗證＋餵 MD5；50 對 MD5，並看最後 24 byte——有 `ChestLar2s`
     *  即寫旗標 0x5AA55AA5 到 0x0803B000，bootloader 下次上電先搬去 app 區。
     *  所以燒完必須斷電重開才會寫入固件，僅 reboot Android（胸板一路有電）不足以生效；
     *  重啟後電源鍵指示燈將依序顯示藍色 → 紅色 → 綠色，綠燈持續亮起即表示更新完成，
     *  方可再次關機並重新開機；面板成功提示已寫明此流程（chest_upgrade_done_power）。 */
    private void doChestUpgradeFrom(final java.io.File file, final int startPage) {
        final int fileLen = (int) file.length();
        final int totalPages = (fileLen + 127) / 128;
        chestUpgradeTotalPages = totalPages;
        chestUpgradeCurrentPage = 0;
        chestUpgradeProgress = 0;
        chestUpgradeStatus = "start";
        upgradeFirstReplyLogged = false;
        EventBus.get().publish("chest_upgrade_progress", "{\"state\":\"start\",\"progress\":0,\"total\":"+totalPages+"}");
        Log.i(TAG, "chest upgrade start len=" + fileLen + " pages=" + totalPages);
        // 起始前強制復位，避免重啟後首頁即 01 失敗（殘留升級態）
        resetState();
        try { Thread.sleep(400); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        try {
            // pure-direct: 升級經 /dev/ttyS1 直發 48/49/50。
            if (!chestReady()) { throw new Exception("chest not ready (pure-direct)"); }
            // 48 START — 若連續3次仍拒收，嘗試先發 END 清狀態再重試。
            // 每次嘗試用新 index（官方每次 sendCommand 都取新 index；遲到舊回覆不會認錯）。
            chestUpgradeStatus = "sending start";
            boolean startOk = false;
            for (int retry = 0; retry < 3; retry++) {
                int idx = nextUpgradeIndex();
                boolean s = HardwareDirectManager.get(appContext).chest().startUpdate(fileLen, idx);
                if (!s) { Thread.sleep(500); continue; }
                if (waitForChestAck((byte)48, idx, 5000)) { startOk = true; break; }
                if (retry == 1) { Log.w(TAG, "start retry with reset"); resetState(); try{Thread.sleep(600);}catch(Exception ignored){} }
            }
            if (!startOk) throw new Exception("start rejected or ack timeout");
            Thread.sleep(150); // 原廠線程無連發，給 MCU 準備
            chestUpgradeStatus = "sending pages";
            // 49 PAGES — 每頁間 30ms 間隔，避免連發撞上心跳 8d 幀；失敗頁會完整印 hex 供定位 170 頁這類點
            // 若 startPage>0，跳過前面已成功的頁（斷點續傳，解決 170 頁後重試首頁即 01）
            try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
                // 先跳過 startPage*128 字節
                if (startPage > 0) {
                    long toSkip = (long) startPage * 128L;
                    long skipped = 0;
                    while (skipped < toSkip) {
                        long n = in.skip(toSkip - skipped);
                        if (n <= 0) break;
                        skipped += n;
                    }
                    Log.i(TAG, "resume from page " + startPage + " skipped=" + skipped);
                }
                byte[] pageBuf = new byte[128];
                int pageIdx = startPage;
                int read;
                while ((read = in.read(pageBuf, 0, 128)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new Exception("interrupted");
                    byte[] sendBuf = java.util.Arrays.copyOf(pageBuf, read);
                    boolean pageOk = false;
                    for (int retry = 0; retry < 3; retry++) {
                        int idx = nextUpgradeIndex();
                        boolean s = HardwareDirectManager.get(appContext).chest().updatePage(sendBuf, read, idx);
                        if (!s) { Thread.sleep(300); continue; }
                        if (waitForChestAck((byte)49, idx, 4000)) { pageOk = true; break; }
                        Log.w(TAG, "page " + pageIdx + " retry " + retry + " dataHead=" + MainActivity.toHex(sendBuf, Math.min(16,read)));
                        Thread.sleep(200);
                    }
                    if (!pageOk) {
                        Log.e(TAG, "page " + pageIdx + " failed data=" + MainActivity.toHex(sendBuf, Math.min(32,read)) + " offset=" + (pageIdx*128));
                        throw new Exception("page " + pageIdx + " failed after 3 retries");
                    }
                    pageIdx++;
                    chestUpgradeCurrentPage = pageIdx;
                    chestUpgradeProgress = (pageIdx * 100) / totalPages;
                    EventBus.get().publish("chest_upgrade_progress",
                        "{\"state\":\"page\",\"page\":"+pageIdx+",\"total\":"+totalPages+",\"progress\":"+chestUpgradeProgress+"}");
                    if (pageIdx % 20 == 0) Log.i(TAG, "chest page " + pageIdx + "/" + totalPages + " " + chestUpgradeProgress + "%");
                    Thread.sleep(30);
                }
            }
            // 50 END (MD5)
            chestUpgradeStatus = "sending end";
            byte[] md5 = md5OfFile(file);
            Log.i(TAG, "chest upgrade md5 " + MainActivity.toHex(md5, md5.length));
            boolean endOk = false;
            for (int retry = 0; retry < 3; retry++) {
                int idx = nextUpgradeIndex();
                boolean s = HardwareDirectManager.get(appContext).chest().endUpdate(md5, idx);
                if (!s) { Thread.sleep(500); continue; }
                if (waitForChestAck((byte)50, idx, 5000)) { endOk = true; break; }
            }
            if (!endOk) throw new Exception("end rejected or ack timeout");
            chestUpgradeProgress = 100;
            chestUpgradeStatus = "success";
            EventBus.get().publish("chest_upgrade_done", "{\"ok\":true,\"progress\":100}");
            Log.i(TAG, "chest upgrade success");
            // 成功後由用戶手動重啟或自動重啟（alpha2services 原流程會重啟）
            EventBus.get().publish("chest_upgrade_progress", "{\"state\":\"success\",\"progress\":100}");
        } catch (Exception e) {
            chestUpgradeStatus = "failed: " + e.getMessage();
            Log.w(TAG, "chest upgrade failed", e);
            EventBus.get().publish("chest_upgrade_done", "{\"ok\":false,\"error\":\"" + MainActivity.jsonSafe(e.getMessage()) + "\"}");
            EventBus.get().publish("chest_upgrade_progress", "{\"state\":\"failed\",\"error\":\"" + MainActivity.jsonSafe(e.getMessage()) + "\"}");
        } finally {
            chestUpgradeInProgress = false;
            chestUpgradeThread = null;
        }
    }

    public synchronized String startChestUpgrade() { return startChestUpgradeFrom(0); }
    public synchronized String startChestUpgradeFrom(int startPage) {
        if (chestUpgradeInProgress) return "already running";
        java.io.File f = new java.io.File(FIRMWARE_PATH);
        if (!f.exists()) return "file not found: " + FIRMWARE_PATH;
        // 硬驗大小：只收 1..114688 app 小鏡像；256KB 全鏡像（含 bootloader）與其他
        // （adb 誤 push／上載損毀）直接拒，不要照燒。
        String sizeErr = firmwareSizeError(f.length());
        if (sizeErr != null) return sizeErr;
        // staging 更新：48 START 會擦 staging 並重設寫入指標＋MD5，續傳必然 END MD5 失敗，直接拒。
        if (startPage > 0) {
            return "resume unsupported for staging update (START erases staging); use startPage=0";
        }
        if (!isPowerEnoughForUpgrade()) {
            int pct = getBatteryPercentForUpgrade();
            return "power not enough (" + pct + "%), need >=50%";
        }
        // pure-direct: 就绪即直驅串口可用，不再 waitChestReady()/binder。
        if (!chestReady()) {
            resetState();
            try { Thread.sleep(800); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            if (!chestReady()) return "chest not ready (pure-direct)";
        }
        if (chestUpgradeStatus.startsWith("failed")) {
            try { Thread.sleep(800); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            resetState();
        }
        chestUpgradeInProgress = true;
        chestUpgradeProgress = startPage * 100 / ((int)(f.length()+127)/128);
        chestUpgradeCurrentPage = startPage;
        chestUpgradeStatus = "starting from " + startPage;
        final int sp = startPage;
        chestUpgradeThread = new Thread(new Runnable() { @Override public void run() { doChestUpgradeFrom(f, sp); } }, "ChestUpgrade");
        chestUpgradeThread.start();
        return null;
    }
    public String getChestUpgradeStatusJson() {
        // 順手帶機上固件檔資訊（前端升級前驗檔用：存在＋合法大小先給燒）。
        java.io.File f = new java.io.File(FIRMWARE_PATH);
        boolean fileExists = f.isFile();
        long fileSize = fileExists ? f.length() : 0;
        return "{\"inProgress\":" + chestUpgradeInProgress + ",\"progress\":" + chestUpgradeProgress
            + ",\"currentPage\":" + chestUpgradeCurrentPage + ",\"totalPages\":" + chestUpgradeTotalPages
            + ",\"status\":\"" + MainActivity.jsonSafe(chestUpgradeStatus) + "\""
            + ",\"fileExists\":" + fileExists
            + ",\"fileSizeBytes\":" + fileSize
            + ",\"filePages\":" + ((fileSize + PAGE_SIZE - 1) / PAGE_SIZE)
            + ",\"smallMaxBytes\":" + FIRMWARE_SMALL_MAX + "}";
    }

    // 調試：讀指定頁 offset 的 32B hex，用於定位 170 頁這類點
    public HttpServer.ApiResponse chestPageResponse(Map<String, String> query) {
        int page = ApiValidator.requireInt(query, "page");
        java.io.File f = new java.io.File(FIRMWARE_PATH);
        if (!f.exists()) return HttpServer.ApiResponse.error("file not found");
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            long skip = (long)page * 128L;
            long s = 0;
            while (s < skip) { long n = in.skip(skip - s); if (n<=0) break; s+=n; }
            byte[] buf = new byte[128];
            int n = in.read(buf);
            if (n <= 0) return HttpServer.ApiResponse.error("page out of range");
            String hex = MainActivity.toHex(buf, n);
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"page\":"+page+",\"offset\":"+skip+",\"hex\":\""+hex+"\"}");
        } catch (Exception e) { return HttpServer.ApiResponse.error(String.valueOf(e.getMessage())); }
    }

    /** 胸板固件上載 - 只接收 1..114688 bytesapp 小鏡像，寫入 /sdcard/AlphaII_CHEST_kernel.bin；256KB 全鏡像（含 bootloader）會被拒。 */
    // synchronized（同 startChestUpgradeFrom 同一把鎖）：升級中唔可以覆蓋韌體檔——FileOutputStream 一開就截斷成 0 byte，
    // 升級 thread 之後讀到新舊混合內容；MD5 係按實際送出嘅 bytes 計，混合但尾部 tag 有效嘅鏡像有機會被 MCU 接受。
    // 同鎖亦避免「check 完未升級 → 升級啟動 → 才開始寫」嘅交錯。
    public synchronized HttpServer.ApiResponse handleChestUpload(Map<String, String> query, byte[] body) {
        if (chestUpgradeInProgress) {
            return HttpServer.ApiResponse.badRequest("chest upgrade in progress; upload refused (would corrupt the image being flashed)");
        }
        if (body == null || body.length == 0) {
            return HttpServer.ApiResponse.badRequest("empty file body");
        }
        // 大小不合直接 400 不寫入（壞 bin 留在這裡、下次升級拿錯檔即變磚；
        // 下次升級拿錯檔即變磚；magic 無文件記載不驗，靠升級時 MCU ACK 把關）。
        // V352 app-update 小鏡像：1..114688 bytes（staging 0x0801F000..0x0803B000）；
        // 256KB 全鏡像含 bootloader，app 更新吃不到，直接拒。
        String sizeErr = firmwareSizeError(body.length);
        if (sizeErr != null) {
            return HttpServer.ApiResponse.badRequest(sizeErr);
        }
        try {
            java.io.File dest = new java.io.File(FIRMWARE_PATH);
            // 先寫暫存檔再 rename：寫到一半失敗（磁碟滿／斷電）唔會留低一個殘缺嘅「韌體」。
            java.io.File tmp = new java.io.File(FIRMWARE_PATH + ".part");
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
                fos.write(body);
                fos.getFD().sync();
            } catch (java.io.IOException | RuntimeException writeErr) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw writeErr;
            }
            if (!tmp.renameTo(dest)) {
                // 部分 Android 外置儲存（FUSE／vfat）renameTo 覆蓋既有檔會失敗：刪舊再試（持鎖、無升級進行，安全）。
                //noinspection ResultOfMethodCallIgnored
                dest.delete();
                if (!tmp.renameTo(dest)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    throw new java.io.IOException("rename failed: " + tmp + " -> " + dest);
                }
            }
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"path\":\"" + dest.getAbsolutePath() + "\",\"sizeBytes\":" + body.length + "}");
        } catch (Exception e) {
            Log.w(TAG, "Chest upload failed", e);
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"" + MainActivity.jsonSafe(String.valueOf(e.getMessage())) + "\"}");
        }
    }
}


