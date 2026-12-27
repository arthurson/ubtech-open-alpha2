package com.open.alpha2;

import android.content.Context;
import android.os.BatteryManager;
import android.util.Log;

import com.ubtechinc.alpha.hardware.HardwareDirectManager;
import com.ubtechinc.alpha.hardware.RobotWire;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 電池模組固件升級：胸板命令 0x45 開始／0x46 資料頁／0x47 完成 (MD5)。
 *
 * RE 依據（官方 upgrade.base.2.003 反彙編，唔係估）：
 * - BatteryModuleUpgradeTaskTask 繼承 EmbeddedModelUpgradeTask：
 *   getUpgradeStartCommand=0x45／getUpgradePageCommand=0x46／getUpgradeEndCommand=0x47，
 *   getUpgradeType=0（TYPE_CHEST＝胸板序列埠；BatteryModuleUpgradeTaskTask 同
 *   ChestModuleUpgradeTaskTask 一樣走胸板，只係 cmd 同 payload 唔同）。
 * - EmbeddedModelUpgradeTask 逐 byte 對過：
 *   START：payload [檔案長度 4 byte 大端]（getCommandParam）；
 *   PAGE ：每次讀 ≤128 byte，payload [長度 2 byte 大端][該頁原始資料]（sendData）；
 *   END  ：payload = 原始 16 byte MD5（sendUpgradeEnd：mMd5 hexString2Bytes）。
 *   每條命令經 SerialCommandExecutor：F8 8F LEN ID INDEX CMD PARAM SUM ED，
 *   ID=1、INDEX 1..127 逐條分配，回覆 [ID INDEX CMD STATUS …]，status==0
 *   先當接受（START 收 status 0 先逐頁燒；頁 status!=0 即停；END status 0＝成功）。
 * - 前置閘同原廠：ConditionUtil.checkCondition(true, 50, -1) → 電量 ≥50%
 *   （與 ChestUpgrade／ServoUpgrade 同一套未知放行、已知需 >=50 規則）。
 * - 原廠無檔案大小閘；本 App 硬閘只收恰好 45056 bytes（0xB000）：
 *   電池 MCU 為 MSP430G2855，app flash 區 0x4000..0xF000 共 0xB000 bytes
 *   （見 docs/legacy-beta3/AIDL_REFERENCE_ALPHA2.md 附錄；提供的原廠
 *   battery-V2.3.bin 亦恰好 45056 bytes，45056/128＝352 頁無餘數）。
 *   其他大小一律拒收（防半燒／錯檔變磚）。
 *
 * 硬閘（絕不妥協）：
 * - 機上固件必須恰好 45056 bytes（上載與 start 兩度檢查）。
 * - 電量未知放行、已知需 ≥50。
 * - 一次只燒一個；升級途中拒絕覆蓋固件檔；可 abort（只停後續頁，已寫入不回滾）。
 * - 與胸板／舵機升級共用胸板串口：ApiDispatcher 另外擋住同時啟動（見 isInProgress）。
 *
 * 進度經 EventBus battery_upgrade_progress／battery_upgrade_done 發布，
 * 前端輪詢 battery/upgrade/status。檔案上載見 handleBatteryUpload。
 * 原廠 START 之後胸板自行將電池 app 送入更新模式再逐頁轉發；END 收到 status 0
 * 即完成（原廠只 setNeededReboot(true) 重啟服務，唔係胸板 staging 那種要斷電先寫入）。
 */
public final class BatteryUpgrade {
    private static final String TAG = "BatteryUpgrade";

    /** 升級用固件檔（上載／燒錄同一路徑，見 handleBatteryUpload／startBatteryUpgrade）。 */
    public static final String FIRMWARE_PATH = "/sdcard/AlphaII_BATTERY_fw.bin";
    /** 唯一接受的固件大小：0xB000＝45056 bytes（MSP430G2855 app 區，原廠 battery-V2.3.bin 實測）。 */
    public static final int FIRMWARE_SIZE = 45056;
    /** 每頁 128B（EmbeddedModelUpgradeTask.PACKET_LEN = 0x80）。 */
    public static final int PAGE_SIZE = 128;
    /** 總頁數 352（45056／128）。 */
    public static final int TOTAL_PAGES = FIRMWARE_SIZE / PAGE_SIZE;

    /** 合法固件大小：恰好 45056 bytes（45056/128＝352 整頁）。 */
    public static boolean isAcceptedFirmwareSize(long len) {
        return len == FIRMWARE_SIZE;
    }

    /** 固件大小不合時的明確原因（null＝合法）。上載與升級啟動共用。 */
    public static String firmwareSizeError(long len) {
        if (isAcceptedFirmwareSize(len)) return null;
        return "bad battery firmware size (" + len + " bytes), need exactly " + FIRMWARE_SIZE
                + " bytes (0xB000, 352 x 128B; e.g. battery-V2.3.bin)";
    }

    private volatile boolean upgradeInProgress = false;
    private volatile boolean abortRequested = false;
    private volatile int upgradeProgress = 0;
    private volatile int upgradeTotalPages = TOTAL_PAGES;
    private volatile int upgradeCurrentPage = 0;
    private volatile String upgradeStatus = "idle";
    private volatile CountDownLatch upgradeLatch;
    private volatile byte upgradeExpectedCmd = 0;
    private volatile int upgradeExpectedIndex = -1;
    private volatile int upgradeAckStatus = -1;
    private volatile Thread upgradeThread;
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

    public BatteryUpgrade(Context context, ChestQuery chestQuery) {
        this.appContext = context.getApplicationContext();
        this.chestQuery = chestQuery;
    }

    /** 升級線程是否進行中（ApiDispatcher 擋胸板／舵機升級同時啟動用）。 */
    public boolean isInProgress() {
        return upgradeInProgress;
    }

    /** 委派給 ChestQuery.chestReady()。 */
    private boolean chestReady() {
        return chestQuery.chestReady();
    }

    /**
     * 認領電池升級 ACK 幀 (0x45/0x46/0x47)，由 MainActivity.onDirectChestFrame 在
     * ChestUpgrade／ServoUpgrade 之後、ChestQuery 之前調用（要先過版本 fallback，
     * 否則 ID=1 長式幀會被 stripSerialFrame 誤當短式／被版本 latch 吞）。
     * 官方語義與胸板升級一致：回覆 [ID INDEX CMD STATUS …]，要 (id=1, cmd, index)
     * 三元配對；STATUS==0 才接受，全部 ECK 最後由 waitForAck 驗 status。
     * @param frame 完整原始幀（parseUpgradeReply 直接讀長式 ID=1 頭）
     * @param payload 已剝頭 payload（短式 fallback 判 cmd 用）
     * @return true = 已認領／已消耗（調用方應直接 return；唔啱配對都照吞，唔好漏落 ChestQuery）。
     */
    public boolean onAckFrame(byte[] frame, byte[] payload, int plen) {
        CountDownLatch latch = upgradeLatch;
        if (latch == null || latch.getCount() <= 0) return false;
        int[] reply = parseUpgradeReply(frame);
        if (reply != null) {
            if (reply[0] != (RobotWire.CHEST_BATTERY_UPDATE_START & 0xFF)
                    && reply[0] != (RobotWire.CHEST_BATTERY_UPDATE_PAGE & 0xFF)
                    && reply[0] != (RobotWire.CHEST_BATTERY_UPDATE_END & 0xFF)) {
                return false;
            }
            // 45/46/47 一律消耗（唔好漏落 ChestQuery）；是否正在等嗰條另計。
            if (reply[0] != (upgradeExpectedCmd & 0xFF)
                    || reply[3] != 1
                    || reply[1] != upgradeExpectedIndex) {
                Log.w(TAG, "battery upgrade ack mismatch want(cmd=" + (upgradeExpectedCmd & 0xFF)
                        + ",id=1,index=" + upgradeExpectedIndex + ") got(cmd=" + reply[0]
                        + ",id=" + reply[3] + ",index=" + reply[1] + ",status=" + reply[2] + ") (consumed)");
                return true;
            }
            upgradeAckStatus = reply[2];
            if (reply[0] == (RobotWire.CHEST_BATTERY_UPDATE_START & 0xFF)
                    || reply[0] == (RobotWire.CHEST_BATTERY_UPDATE_END & 0xFF)
                    || !upgradeFirstReplyLogged) {
                upgradeFirstReplyLogged = true;
                Log.i(TAG, "battery upgrade ack cmd=" + reply[0] + " id=" + reply[3] + " index=" + reply[1]
                        + " status=" + reply[2] + " raw=" + MainActivity.toHex(frame, frame.length));
            }
            latch.countDown();
            return true;
        }
        // 後備：非長式幀先用已剝頭 payload 判 cmd；45/46/47 照消耗但不認帳。
        if (plen < 1) return false;
        byte cmd = payload[0];
        if (cmd != RobotWire.CHEST_BATTERY_UPDATE_START
                && cmd != RobotWire.CHEST_BATTERY_UPDATE_PAGE
                && cmd != RobotWire.CHEST_BATTERY_UPDATE_END) return false;
        Log.w(TAG, "battery upgrade ack non-long-form cmd=" + (cmd & 0xFF) + " (consumed, no credit)");
        return true;
    }

    /** 由原始幀解析官方升級回覆 [ID INDEX CMD PARAM…]，回 {cmd, index, status, id}
     *  （status＝首 param byte，無 param 即 0＝接受）。與 ChestUpgrade.parseUpgradeReply 同款。
     *  不是完整長式幀回 null。 */
    private static int[] parseUpgradeReply(byte[] frame) {
        if (frame == null) return null;
        int n = frame.length;
        for (int i = 0; i + 5 < n; i++) {
            if ((frame[i] & 0xFF) == 0xF8 && (frame[i + 1] & 0xFF) == 0x8F) {
                int len = frame[i + 2] & 0xFF;
                if (i + len + 1 > n) continue;
                if (frame[i + len] != (byte) 0xED) continue;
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
            return (level * 100) / scale;
        } catch (Exception e) { return -1; }
    }

    private boolean isPowerEnoughForUpgrade() {
        int pct = getBatteryPercentForUpgrade();
        return pct < 0 || pct >= 50; // 未知時放行，已知需 >=50，與官方 ConditionUtil 一致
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

    private boolean waitForAck(byte expectedCmd, int expectedIndex, long timeoutMs) {
        upgradeExpectedCmd = expectedCmd;
        upgradeExpectedIndex = expectedIndex;
        upgradeAckStatus = -1;
        CountDownLatch latch = new CountDownLatch(1);
        upgradeLatch = latch;
        try {
            boolean ok = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            // 不是自己這代 latch（abort 清過）即不要再行，回 false 等上層退出。
            if (upgradeLatch != latch) return false;
            if (!ok) {
                Log.w(TAG, "battery upgrade ack timeout cmd=" + (expectedCmd & 0xFF)
                        + " index=" + expectedIndex);
                return false;
            }
            if (upgradeAckStatus != 0) {
                Log.w(TAG, "battery upgrade ack rejected cmd=" + (expectedCmd & 0xFF)
                        + " status=" + upgradeAckStatus);
                return false;
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            upgradeLatch = null;
        }
    }

    private void resetState() {
        try {
            upgradeLatch = null;
            chestQuery.reset();
            Thread.sleep(400);
        } catch (Exception ignored) {}
    }

    /** 中止升級 (battery/upgrade/abort)：清狀態 + 叫醒等待中的 latch，只停後續頁。 */
    public synchronized void abort() {
        abortRequested = true;
        CountDownLatch latch = upgradeLatch;
        upgradeLatch = null;
        if (latch != null) {
            while (latch.getCount() > 0) latch.countDown();
        }
        resetState();
        upgradeInProgress = false;
        upgradeStatus = "aborted";
    }

    /**
     * 真正升級線程：0x45(4B 長度)->0x46*352 頁([2B 長度]+≤128B)->0x47(16B MD5)，
     * ID=1＋INDEX 1..127 滾動，回覆 status==0 先接受（官方 EmbeddedModelUpgradeTask
     * ＋SerialCommandExecutor 反彙編同款）。每頁最多 3 次重試（每次新 index），
     * 頁間 30ms（與 ChestUpgrade 相同節奏，避免撞心跳幀）。
     */
    private void doBatteryUpgradeFrom(final java.io.File file) {
        final int fileLen = (int) file.length();
        final int totalPages = (fileLen + PAGE_SIZE - 1) / PAGE_SIZE;
        upgradeTotalPages = totalPages;
        upgradeCurrentPage = 0;
        upgradeProgress = 0;
        upgradeStatus = "start";
        upgradeFirstReplyLogged = false;
        EventBus.get().publish("battery_upgrade_progress",
                "{\"state\":\"start\",\"progress\":0,\"total\":" + totalPages + "}");
        Log.i(TAG, "battery upgrade start len=" + fileLen + " pages=" + totalPages);
        resetState();
        try { Thread.sleep(400); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        try {
            if (abortRequested) throw new Exception("aborted");
            if (!chestReady()) { throw new Exception("chest not ready (pure-direct)"); }
            // 0x45 START — 若連續 3 次仍拒收，中途一次清狀態再試（與 ChestUpgrade 相同）。
            upgradeStatus = "sending start";
            boolean startOk = false;
            for (int retry = 0; retry < 3; retry++) {
                if (abortRequested) throw new Exception("aborted");
                int idx = nextUpgradeIndex();
                boolean s = HardwareDirectManager.get(appContext).chest().startBatteryUpdate(fileLen, idx);
                if (!s) { Thread.sleep(500); continue; }
                if (waitForAck(RobotWire.CHEST_BATTERY_UPDATE_START, idx, 5000)) { startOk = true; break; }
                if (abortRequested) throw new Exception("aborted");
                if (retry == 1) {
                    Log.w(TAG, "battery start retry with reset");
                    resetState();
                    try { Thread.sleep(600); } catch (Exception ignored) {}
                }
            }
            if (!startOk) throw new Exception("start rejected or ack timeout");
            Thread.sleep(150); // 給 MCU 準備（與原廠無連發節奏一致）
            upgradeStatus = "sending pages";
            // 0x46 PAGES — 128B 一頁，最後一頁可不足 128B（實際檔案為 352 整頁）。
            try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
                byte[] pageBuf = new byte[PAGE_SIZE];
                int pageIdx = 0;
                int read;
                while ((read = in.read(pageBuf, 0, PAGE_SIZE)) != -1) {
                    if (abortRequested) throw new Exception("aborted");
                    if (Thread.currentThread().isInterrupted()) throw new Exception("interrupted");
                    byte[] sendBuf = java.util.Arrays.copyOf(pageBuf, read);
                    boolean pageOk = false;
                    for (int retry = 0; retry < 3; retry++) {
                        if (abortRequested) throw new Exception("aborted");
                        int idx = nextUpgradeIndex();
                        boolean s = HardwareDirectManager.get(appContext).chest()
                                .updateBatteryPage(sendBuf, read, idx);
                        if (!s) { Thread.sleep(300); continue; }
                        if (waitForAck(RobotWire.CHEST_BATTERY_UPDATE_PAGE, idx, 4000)) { pageOk = true; break; }
                        if (abortRequested) throw new Exception("aborted");
                        Log.w(TAG, "battery page " + pageIdx + " retry " + retry
                                + " dataHead=" + MainActivity.toHex(sendBuf, Math.min(16, read)));
                        Thread.sleep(200);
                    }
                    if (!pageOk) {
                        Log.e(TAG, "battery page " + pageIdx + " failed data="
                                + MainActivity.toHex(sendBuf, Math.min(32, read))
                                + " offset=" + (pageIdx * PAGE_SIZE));
                        throw new Exception("page " + pageIdx + " failed after 3 retries");
                    }
                    pageIdx++;
                    upgradeCurrentPage = pageIdx;
                    upgradeProgress = (pageIdx * 100) / totalPages;
                    EventBus.get().publish("battery_upgrade_progress",
                            "{\"state\":\"page\",\"page\":" + pageIdx + ",\"total\":" + totalPages
                                    + ",\"progress\":" + upgradeProgress + "}");
                    if (pageIdx % 20 == 0) {
                        Log.i(TAG, "battery page " + pageIdx + "/" + totalPages + " " + upgradeProgress + "%");
                    }
                    Thread.sleep(30);
                }
                if (pageIdx != totalPages) {
                    throw new Exception("short read file: sent " + pageIdx + "/" + totalPages + " pages");
                }
            }
            // 0x47 END — 原始 16 byte MD5（不是 ASCII hex）。
            if (abortRequested) throw new Exception("aborted");
            upgradeStatus = "sending end";
            byte[] md5 = md5OfFile(file);
            Log.i(TAG, "battery upgrade md5 " + MainActivity.toHex(md5, md5.length));
            boolean endOk = false;
            for (int retry = 0; retry < 3; retry++) {
                if (abortRequested) throw new Exception("aborted");
                int idx = nextUpgradeIndex();
                boolean s = HardwareDirectManager.get(appContext).chest().endBatteryUpdate(md5, idx);
                if (!s) { Thread.sleep(500); continue; }
                if (waitForAck(RobotWire.CHEST_BATTERY_UPDATE_END, idx, 5000)) { endOk = true; break; }
                if (abortRequested) throw new Exception("aborted");
                Thread.sleep(200);
            }
            if (!endOk) throw new Exception("end rejected or ack timeout");
            upgradeProgress = 100;
            upgradeStatus = "success";
            EventBus.get().publish("battery_upgrade_done", "{\"ok\":true,\"progress\":100}");
            EventBus.get().publish("battery_upgrade_progress", "{\"state\":\"success\",\"progress\":100}");
            Log.i(TAG, "battery upgrade success");
        } catch (Exception e) {
            if (abortRequested) {
                upgradeStatus = "aborted";
                EventBus.get().publish("battery_upgrade_done",
                        "{\"ok\":false,\"aborted\":true,\"error\":\"aborted\"}");
                EventBus.get().publish("battery_upgrade_progress",
                        "{\"state\":\"aborted\",\"error\":\"aborted\"}");
                Log.i(TAG, "battery upgrade aborted");
            } else {
                upgradeStatus = "failed: " + e.getMessage();
                Log.w(TAG, "battery upgrade failed", e);
                EventBus.get().publish("battery_upgrade_done",
                        "{\"ok\":false,\"error\":\"" + MainActivity.jsonSafe(e.getMessage()) + "\"}");
                EventBus.get().publish("battery_upgrade_progress",
                        "{\"state\":\"failed\",\"error\":\"" + MainActivity.jsonSafe(e.getMessage()) + "\"}");
            }
        } finally {
            upgradeInProgress = false;
            upgradeThread = null;
        }
    }

    public synchronized String startBatteryUpgrade() {
        // abort() 會即刻標 inProgress=false；等舊線程真正退出先准再開（否則舊線程見到
        // abortRequested 被新一次 start 清返 false 會同新線程一齊爭胸板串口）。
        if (upgradeInProgress || (upgradeThread != null && upgradeThread.isAlive())) return "already running";
        java.io.File f = new java.io.File(FIRMWARE_PATH);
        if (!f.exists()) return "file not found: " + FIRMWARE_PATH;
        String sizeErr = firmwareSizeError(f.length());
        if (sizeErr != null) return sizeErr;
        if (!isPowerEnoughForUpgrade()) {
            int pct = getBatteryPercentForUpgrade();
            return "power not enough (" + pct + "%), need >=50%";
        }
        if (!chestReady()) {
            resetState();
            try { Thread.sleep(800); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            if (!chestReady()) return "chest not ready (pure-direct)";
        }
        if (upgradeStatus.startsWith("failed")) {
            try { Thread.sleep(800); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            resetState();
        }
        upgradeInProgress = true;
        abortRequested = false;
        upgradeProgress = 0;
        upgradeCurrentPage = 0;
        upgradeTotalPages = TOTAL_PAGES;
        upgradeStatus = "starting";
        upgradeThread = new Thread(new Runnable() {
            @Override public void run() { doBatteryUpgradeFrom(f); }
        }, "BatteryUpgrade");
        upgradeThread.start();
        return null;
    }

    public String getBatteryUpgradeStatusJson() {
        java.io.File f = new java.io.File(FIRMWARE_PATH);
        boolean fileExists = f.isFile();
        long fileSize = fileExists ? f.length() : 0;
        return "{\"inProgress\":" + upgradeInProgress + ",\"progress\":" + upgradeProgress
            + ",\"currentPage\":" + upgradeCurrentPage + ",\"totalPages\":" + upgradeTotalPages
            + ",\"status\":\"" + MainActivity.jsonSafe(upgradeStatus) + "\""
            + ",\"fileExists\":" + fileExists
            + ",\"fileSizeBytes\":" + fileSize
            + ",\"filePages\":" + ((fileSize + PAGE_SIZE - 1) / PAGE_SIZE)
            + ",\"wantSizeBytes\":" + FIRMWARE_SIZE + "}";
    }

    /** 電池固件上載 — 只收恰好 45056 bytes（0xB000）app 鏡像，寫入 /sdcard/AlphaII_BATTERY_fw.bin。 */
    // synchronized（同 startBatteryUpgrade 同一把鎖）：升級中唔可以覆蓋固件檔（截斷會令燒錄讀到新舊混合內容）。
    public synchronized HttpServer.ApiResponse handleBatteryUpload(Map<String, String> query, byte[] body) {
        if (upgradeInProgress || (upgradeThread != null && upgradeThread.isAlive())) {
            return HttpServer.ApiResponse.badRequest(
                    "battery upgrade in progress; upload refused (would corrupt the image being flashed)");
        }
        if (body == null || body.length == 0) {
            return HttpServer.ApiResponse.badRequest("empty file body");
        }
        String sizeErr = firmwareSizeError(body.length);
        if (sizeErr != null) {
            return HttpServer.ApiResponse.badRequest(sizeErr);
        }
        try {
            java.io.File dest = new java.io.File(FIRMWARE_PATH);
            // 先寫暫存檔再 rename：寫到一半失敗（磁碟滿／斷電）唔會留低殘缺「韌體」。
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
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"path\":\"" + dest.getAbsolutePath()
                    + "\",\"sizeBytes\":" + body.length + "}");
        } catch (Exception e) {
            Log.w(TAG, "Battery upload failed", e);
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\""
                    + MainActivity.jsonSafe(String.valueOf(e.getMessage())) + "\"}");
        }
    }
}
