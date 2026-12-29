package com.open.alpha2;

import android.content.Context;
import android.util.Log;

import com.ubtechinc.alpha.hardware.HardwareDirectManager;
import com.ubtechinc.alpha.hardware.RobotWire;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 胸口 MCU 同步查詢：韌體版本 (cmd 51)、電池固件版本 (cmd 57) 與 SN/UUID (cmd 55)，pure-direct。
 *
 * 擁有關係：
 * - MainActivity.onDirectChestFrame() 收到胸串口幀先處理心跳/避障/mute/PIR/
 *   升級 ACK，剩低交給 {@link #onFrame} 認領版本/UUID 回覆。
 * - handleApi chest/version、misc/request_uuid、system/discover、
 *   胸升級 reset 經這裡做阻塞查詢 (HttpServer worker thread，可阻塞)。
 *
 * 線程：latch 欄位 volatile，兩個查詢同時行會互踩
 * (後者覆蓋前者的 latch)，調用方本來就不會並行。
 */
public final class ChestQuery {
    private static final String TAG = "ChestQuery";

    /** set_uuid 經本 App 成功寫入的上次 SN 長度, 下次讀回用來截尾 (見
     *  truncateUuidTail)。無記錄 (-1) 就行 pattern/大小寫規則。 */
    public static final String PREF_UUID_WRITTEN_LEN = "uuid_written_len";

    private final Context appContext;
    private final RobotStub robot;

    /** servo/abs/back/trim 四組查詢各自共用單一 latch+expectId，並發會互相覆蓋，統一串行化。 */
    private final Object servoQueryLock = new Object();

    // 真實胸口 MCU 韌體版本查詢 (CHEST_READ_VERSION 51 / 0x33) 用的
    // 同步等待狀態，供 queryFirmwareVersion() 阻塞等待 (HttpServer worker
    // thread，非主 thread)，onFrame() 回調一到就 countDown。
    private volatile CountDownLatch chestVersionLatch;
    private volatile byte[] chestVersionRaw;
    private volatile int chestVersionLen;
    // 機械人 SN/UUID 直讀 (CHEST_READ_SID_EEPROM 55 / 0x37) 用的
    // 同步等待狀態，同一個 pattern。機身已無 alpha2services,
    // robot.requestRobotUUID() 的 broadcast 永遠無人回覆。
    private volatile CountDownLatch chestUuidLatch;
    private volatile byte[] chestUuidRaw;
    private volatile int chestUuidLen;
    // 單舵機實際讀取 (cmd 13 / 0x0d) 用的同步等待狀態。官方 PC tuner
    // 實測 wire 格式：查詢 f8 8f 08 05 00 0d <id> <sum> ed；正常回覆
    // f8 8f 0b 05 00 0d 00 <id> <hi> <lo> <sum> ed（BE16 signed），
    // 壞舵機（如本機 5/6 號，硬件問題）回短 error 幀
    // f8 8f 09 05 00 0d 01 <id> <sum> ed（無角度值）。
    private volatile CountDownLatch servoLatch;
    private volatile int servoExpectId = -1;
    private volatile Integer servoValue = null;
    private volatile boolean servoError = false;
    // trim 寫入 (cmd 12) 回覆 latch。回覆 09 05 00 0c 00 <id>
    // = OK，01 <id> = 該軸無回授（與 0d 一樣，本機 5/6 號即此例）。
    private volatile CountDownLatch trimLatch;
    private volatile int trimExpectId = -1;
    private volatile Boolean trimOk = null;
    // 單舵機絕對角度實際讀取 (cmd 6 / 0x06) latch。實機 verified
    // 格式：查詢 f8 8f 08 00 00 06 <id> <sum> ed；回覆
    // f8 8f 0b 00 00 06 00 <id> <hi> <lo> <sum> ed（BE16，與 servo/one 與單位，
    // 跟位誤差約 1°——注意不是 cmd 13 那個 trim/偏差）。只認領等待中那顆 id。
    private volatile CountDownLatch absAngleLatch;
    private volatile int absAngleExpectId = -1;
    private volatile Integer absAngleValue = null;
    // relaxAllNoWait 發完就走、不等回覆：在這個時間點之前到的 cmd6 回覆幀照樣認領並丟棄
    //（elapsedRealtime），免得落去舊版本 fallback 被誤吞。
    private volatile long absAngleDrainUntilMs = 0;
    /**
     * cmd6 廣播 id 試驗值：-1＝關（預設，逐顆發）。實機用 debug/serial/send 試過
     * f8 8f 08 00 00 06 <id> <sum> ed（id=0x00 sum=0e／0xFE sum=0c／0xFF sum=0d），
     * 確認全身舵機都脫力先填入來（0–255）。
     */
    static final int RELAX_BROADCAST_ID = -1;
    /**
     * 跌倒時只放鬆這些舵機：右臂 1/2/3、左臂 4/5/6、右指 17、左指 18、頭 19/20；
     * 雙腳（7–16）不放鬆，保持上力。因為廣播會連腳一起鬆，所以只要這個名單不是全部，
     * 廣播就自動不用。要改放鬆範圍就改這個陣列。
     */
    static final int[] RELAX_IDS = {1, 2, 3, 4, 5, 6, 17, 18, 19, 20};

    static boolean isRelaxId(int id) {
        for (int r : RELAX_IDS) if (r == id) return true;
        return false;
    }
    // 單舵機回讀角度 (cmd 23 / 0x17) latch。PC 工具「讀角度 6」同款問法
    // （官方 flag 在 0x06／0x17 之間切，問法與 0x06 鏡像）：查詢
    // f8 8f 08 00 00 17 <id> <sum> ed；預期回覆
    // f8 8f 0b 00 00 17 00 <id> <hi> <lo> <sum> ed（BE16，與 servo/one 與單位）。
    // 未實測：回覆形狀／讀會不會鬆舵機／有無短 error 幀，一律先按 0x06 處理，
    // 實測後補。只認領等待中那顆 id。
    private volatile CountDownLatch backAngleLatch;
    private volatile int backAngleExpectId = -1;
    private volatile Integer backAngleValue = null;
    // 改舵機 ID (cmd 10 / 0x0a) latch。查詢
    // f8 8f 09 05 00 0a <舊id> <新id> <sum> ed；預期回覆
    // payload [10, status, ...]（status 0 = OK，與 cmd12/升級 ACK 同一套語義）。
    // 只認領等待中那次（單發不重試，見 modifyServoId）。
    private volatile CountDownLatch modifyIdLatch;
    private volatile Boolean modifyIdOk = null;
    // 馬達韌體版本讀取（cmd 14 / 0x0e）鎖存器。查詢 f8 8f 08 05 00 0e <id>
    // <sum> ed；回覆格式尚未驗證（首次實機讀取時，原始位元組會顯示在 logcat
    // 與 API 的 rawHex 中）。等待期間認領任何 payload[0]==14 的資料，並保留
    // 原始 payload。
    private volatile CountDownLatch motorVerLatch;
    private volatile byte[] motorVerPayload = null;
    // 馬達硬體資訊讀取（cmd 33 / 0x21）鎖存器。查詢 f8 8f 08 05 00 21 <id>
    // <sum> ed；回覆格式尚未驗證。等待期間認領任何 payload[0]==33 的資料，並
    // 保留原始 payload。
    private volatile CountDownLatch motorHwLatch;
    private volatile byte[] motorHwPayload = null;
    // 電池固件版本 (cmd 57 POWER_INFO / 0x39, payload [3]) latch。官方
    // VersionCollector 同款問法（iz 命令 cmd 57 [3]）；回覆 payload =
    // [57, 3, ASCII 版本…]，payload[1]==3 時版本字串由 payload[2] 起
    // （官方 SoftwareVersionUtils.parseBatteryVersion 原文）。
    private volatile CountDownLatch batteryVerLatch;
    private volatile byte[] batteryVerPayload = null;

    // 胸板 RTC 讀寫 (cmd 0x1D 讀 / 0x1C 寫) 共用 latch，read/write 都 synchronized 序列化。
    private volatile CountDownLatch rtcLatch;
    private volatile byte[] rtcPayload;
    private volatile int rtcExpectCmd = -1;

    /** @return 回覆 payload（bytes[0]=0x1D）；逾時／發送失敗回 null。 */
    synchronized byte[] queryRtc(long timeoutMs) {
        CountDownLatch latch = new CountDownLatch(1);
        rtcPayload = null;
        rtcExpectCmd = ChestRtc.CMD_READ;
        rtcLatch = latch;
        try {
            if (!HardwareDirectManager.get(appContext).chest().sendRaw(ChestRtc.readFrame())) return null;
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            return rtcPayload;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            rtcLatch = null;
            rtcExpectCmd = -1;
        }
    }

    /** 胸板 RTC 讀取（對外公用，委派 queryRtc）。 */
    public byte[] readRtc(long timeoutMs) {
        return queryRtc(timeoutMs);
    }

    /** 胸板 RTC 寫入 (cmd 0x1C)：寫 7 bytes [年-2000, 月, 日, 星期, 時, 分, 秒]，
     *  等 firmware 回 ACK payload [0x1C, status]（status=0 成功）。 */
    public synchronized boolean writeRtc(byte[] time7, long timeoutMs) {
        if (!chestReady() || time7 == null || time7.length != 7) return false;
        CountDownLatch latch = new CountDownLatch(1);
        rtcPayload = null;
        rtcExpectCmd = ChestRtc.CMD_WRITE;
        rtcLatch = latch;
        try {
            if (!HardwareDirectManager.get(appContext).chest().sendRaw(ChestRtc.writeFrame(time7))) return false;
            boolean ok = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            byte[] reply = rtcPayload;
            if (!ok || reply == null || reply.length < 2
                    || (reply[0] & 0xFF) != ChestRtc.CMD_WRITE) {
                Log.w(TAG, "writeRtc no ACK from chest");
                return false;
            }
            if (reply[1] != 0) {
                Log.w(TAG, "writeRtc rejected status=" + (reply[1] & 0xFF));
                return false;
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            rtcLatch = null;
            rtcExpectCmd = -1;
        }
    }

    public ChestQuery(Context context, RobotStub robot) {
        this.appContext = context.getApplicationContext();
        this.robot = robot;
    }

    /** package-private - ChestUpgrade delegate 這個 method 過來, 不再自己複製
     *  多一份一樣的 chest availability 檢查邏輯（實現見 DirectProbes）。 */
    boolean chestReady() {
        return DirectProbes.isChestReady(appContext);
    }

    /**
     * 認領版本/UUID 回覆幀 (由 MainActivity.onDirectChestFrame 在升級 ACK
     * 之後調用，順序不變：升級優先，UUID 次之，版本最後 fallback)。
     * @return true = 已認領 (調用方應直接 return)。
     */
    public boolean onFrame(byte[] frame, byte[] payload, int plen) {
        CountDownLatch rtc = rtcLatch;
        if (rtc != null && plen >= 1) {
            int cmd = payload[0] & 0xFF;
            int expect = rtcExpectCmd;
            boolean rtcReadReply = cmd == ChestRtc.CMD_READ && expect == ChestRtc.CMD_READ && plen >= 8;
            // 0x1C 寫入 ACK = [0x1C, status]（plen=2），唔係讀取嗰種 7-byte payload。
            boolean rtcWriteAck = cmd == ChestRtc.CMD_WRITE && expect == ChestRtc.CMD_WRITE && plen >= 2;
            if (rtcReadReply || rtcWriteAck) {
                rtcPayload = java.util.Arrays.copyOf(payload, plen);
                rtc.countDown();
                return true;
            }
        }
        // UUID/SN 回覆 latch (cmd 55)。放在版本 latch 之前優先處理,
        // 避免版本查詢的 fallback 誤吞 uuid 幀 (uuid 幀 plen 很長, 不是 sonar ack /
        // obstacle, 舊 fallback 條件會當它是版本回覆)。
        if (chestUuidLatch != null && chestUuidLatch.getCount() > 0) {
            boolean isUuid = isUuidFrame(frame, frame.length)
                    || (plen >= 1 && payload[0] == RobotWire.CHEST_READ_SID_EEPROM);
            if (isUuid) {
                chestUuidRaw = java.util.Arrays.copyOf(frame, frame.length);
                chestUuidLen = frame.length;
                chestUuidLatch.countDown();
                return true;
            }
        }
        // 舵機實際讀取回覆 latch (cmd 13)。只認領等待中那顆 id，
        // 其他 id 的回覆交還（return false），免得 20 連讀時吞錯幀。
        if (servoLatch != null && servoLatch.getCount() > 0
                && plen >= 3 && payload[0] == 13) {
            int rid = payload[2] & 0xFF;
            if (rid == servoExpectId) {
                if (plen >= 5 && payload[1] == 0) {
                    int hi = payload[3] & 0xFF, lo = payload[4] & 0xFF;
                    servoValue = (int) (short) ((hi << 8) | lo);
                    servoError = false;
                    servoLatch.countDown();
                    return true;
                }
                if (plen == 3 && payload[1] == 1) {
                    // 短 error 幀：舵機無回授（本機 5/6 號硬件壞即此例）
                    servoValue = null;
                    servoError = true;
                    servoLatch.countDown();
                    return true;
                }
            }
            return false;
        }
        // trim 寫入回覆 latch (cmd 12)。同樣只認領等待中那顆 id。
        if (trimLatch != null && trimLatch.getCount() > 0
                && plen >= 3 && payload[0] == 12) {
            int rid = payload[2] & 0xFF;
            if (rid == trimExpectId) {
                if (payload[1] == 0) {
                    trimOk = Boolean.TRUE;
                    trimLatch.countDown();
                    return true;
                }
                if (plen == 3 && payload[1] == 1) {
                    trimOk = Boolean.FALSE;
                    trimLatch.countDown();
                    return true;
                }
            }
            return false;
        }
        // relaxAllNoWait 的回覆：沒有人等，直接吞了（見 absAngleDrainUntilMs）。
        if (absAngleLatch == null && plen >= 5 && payload[0] == 6
                && android.os.SystemClock.elapsedRealtime() < absAngleDrainUntilMs) {
            return true;
        }
        // 絕對角度回覆 latch (cmd 6)。只認領等待中那顆 id，
        // 其他交還（return false），免得 20 連讀時吞錯幀。注意放在版本
        // fallback 之前——06 回覆 plen=5 會被舊 fallback 誤吞。
        if (absAngleLatch != null && absAngleLatch.getCount() > 0
                && plen >= 5 && payload[0] == 6) {
            int rid = payload[2] & 0xFF;
            if (rid == absAngleExpectId) {
                if (payload[1] == 0) {
                    int hi = payload[3] & 0xFF, lo = payload[4] & 0xFF;
                    absAngleValue = (hi << 8) | lo;
                    absAngleLatch.countDown();
                    return true;
                }
            }
            return false;
        }
        // 回讀角度回覆 latch (cmd 23 / 0x17)。只認領等待中那顆 id，
        // 其他交還（return false）。與 0x06 一樣放版本 fallback 之前——
        // plen=5 回覆一樣會被舊 fallback 誤吞。
        if (backAngleLatch != null && backAngleLatch.getCount() > 0
                && plen >= 5 && payload[0] == 23) {
            int rid = payload[2] & 0xFF;
            if (rid == backAngleExpectId) {
                if (payload[1] == 0) {
                    int hi = payload[3] & 0xFF, lo = payload[4] & 0xFF;
                    backAngleValue = (hi << 8) | lo;
                    backAngleLatch.countDown();
                    return true;
                }
            }
            return false;
        }
        // 馬達韌體版本回覆鎖存器（cmd 14）。僅在等待時認領；格式尚未驗證，因此保
        // 留原始 payload（複本）供 API 層解析。
        if (motorVerLatch != null && motorVerLatch.getCount() > 0
                && plen >= 1 && (payload[0] & 0xFF) == 14) {
            motorVerPayload = java.util.Arrays.copyOf(payload, plen);
            motorVerLatch.countDown();
            return true;
        }
        // 馬達硬體資訊回覆鎖存器（cmd 33）。僅在等待時認領；格式尚未驗證，因此保
        // 留原始 payload（複本）供 API 層使用。
        if (motorHwLatch != null && motorHwLatch.getCount() > 0
                && plen >= 1 && (payload[0] & 0xFF) == 33) {
            motorHwPayload = java.util.Arrays.copyOf(payload, plen);
            motorHwLatch.countDown();
            return true;
        }
        // 修改舵機 id 回覆鎖存器（cmd 10）。僅在等待時認領。格式尚未驗證：視為
        // [10, status, ...]（status 0 = 正常），與 cmd12 相同。
        if (modifyIdLatch != null && modifyIdLatch.getCount() > 0
                && plen >= 2 && (payload[0] & 0xFF) == 10) {
            if (payload[1] == 0) {
                modifyIdOk = Boolean.TRUE;
            } else {
                modifyIdOk = Boolean.FALSE;
            }
            modifyIdLatch.countDown();
            return true;
        }
        // 電池版本 latch (cmd 57)：只認等待中那次，keep payload（[57, 3, …]），
        // 解析交 parseBatteryVersion。要放在版本 latch fallback 之前，
        // 否則 57 回覆會被版本 fallback 誤吞。
        if (batteryVerLatch != null && batteryVerLatch.getCount() > 0
                && plen >= 2 && (payload[0] & 0xFF) == RobotWire.CHEST_POWER_INFO) {
            batteryVerPayload = java.util.Arrays.copyOf(payload, plen);
            batteryVerLatch.countDown();
            return true;
        }
        // 版本 latch：完整幀優先（isVersionFrame 認 F8 8F），否則按 payload fallback
        if (chestVersionLatch != null && chestVersionLatch.getCount() > 0) {
            boolean isVer = isVersionFrame(frame, frame.length, RobotWire.CHEST_READ_VERSION);
            boolean isFallback = false;
            if (!isVer) {
                boolean isSonarAck = (plen == 2 && payload[0] == 4 && payload[1] == 0);
                boolean isObstacle = (plen >= 2 && payload[0] == (byte) -127);
                boolean isUuid = (plen >= 1 && payload[0] == RobotWire.CHEST_READ_SID_EEPROM);
                if (plen >= 1 && !isSonarAck && !isObstacle && !isUuid) {
                    isFallback = true;
                }
            }
            if (isVer || isFallback) {
                if (isVer) {
                    chestVersionRaw = java.util.Arrays.copyOf(frame, frame.length);
                    chestVersionLen = frame.length;
                } else {
                    chestVersionRaw = java.util.Arrays.copyOf(payload, plen);
                    chestVersionLen = plen;
                }
                chestVersionLatch.countDown();
                return true;
            }
        }
        return false;
    }

    /** 清掉未完成的等待 (胸升級開始前調用，和以前 resetChestUpgradeState 一致)。 */
    public void reset() {
        chestVersionLatch = null;
        chestUuidLatch = null;
        servoLatch = null;
        servoExpectId = -1;
        trimLatch = null;
        trimExpectId = -1;
        absAngleLatch = null;
        absAngleExpectId = -1;
        backAngleLatch = null;
        backAngleExpectId = -1;
        modifyIdLatch = null;
        modifyIdOk = null;
        motorVerLatch = null;
        motorVerPayload = null;
        motorHwLatch = null;
        motorHwPayload = null;
        batteryVerLatch = null;
        batteryVerPayload = null;
        rtcLatch = null;
        rtcPayload = null;
        rtcExpectCmd = -1;
    }

    /** 最後一次版本回覆原幀 (拷貝，可 null)，供升級超時診斷 log 用。 */
    public byte[] getLastVersionRaw() {
        byte[] raw = chestVersionRaw;
        return raw != null ? java.util.Arrays.copyOf(raw, raw.length) : null;
    }

    /** 最後一次 UUID 回覆原幀 (拷貝，可 null)，供 request_uuid 診斷用。 */
    public byte[] getLastUuidRaw() {
        byte[] raw = chestUuidRaw;
        return raw != null ? java.util.Arrays.copyOf(raw, raw.length) : null;
    }

    /**
     * 判斷一段 raw serial 回調是否為版本幀 (CHEST_READ_VERSION / HEADER_READ_VERSION 51)。
     * 標準 wire 格式: F8 8F len 01/00 00 33 payload sum ED，其中 33h=51。
     * 為兼容多次連幀或 SDK 預剝 header 的情況，掃描整段 bytes 內任何 F8 8F 窗口。
     */
    private static boolean isVersionFrame(byte[] bytes, int len, byte expectedCmd) {
        if (bytes == null || len < 8) return false;
        int n = Math.min(len, bytes.length);
        for (int i = 0; i + 5 < n; i++) {
            if ((bytes[i] & 0xFF) == 0xF8 && (bytes[i + 1] & 0xFF) == 0x8F) {
                if (i + 5 >= n) continue;
                if (bytes[i + 5] == expectedCmd) {
                    // 進一步確認：len byte 與實際長度大致相符 (7+payloadLen)
                    // 不強校驗 checksum，避免韌體差異導致誤判
                    return true;
                }
            }
        }
        // 兼容 SDK 已剝頭只剩 payload 的極端情況：單字節就是 cmd 的回顯
        // 此分支由外層 fallback 邏輯處理，這裡只認標準幀
        return false;
    }

    /**
     * 從版本幀中抽出 payload 並解碼為可讀字串。
     * 1) 若為標準 F8 8F 幀，payload = bytes[6 .. 6+payloadLen-1], payloadLen = (lenByte &0xFF)-7
     * 2) 若非標準幀（fallback），整段 bytes 即 payload
     * 解碼策略：先嘗試 ASCII 打印字符，若全為可打印則直接返回；否則返回點分十進制 (例如 1.18.3)
     * 或 hex 兜底。
     */
    private static String parseVersionFrame(byte[] bytes, int len) {
        if (bytes == null || len <= 0) return null;
        int n = Math.min(len, bytes.length);
        byte[] payload = null;
        int payloadLen = 0;
        // 嘗試按標準幀解析
        for (int i = 0; i + 5 < n; i++) {
            if ((bytes[i] & 0xFF) == 0xF8 && (bytes[i + 1] & 0xFF) == 0x8F) {
                if (bytes[i + 5] == RobotWire.CHEST_READ_VERSION /* 與 HEADER_READ_VERSION 與值 51 */) {
                    int lenByte = bytes[i + 2] & 0xFF;
                    int pl = lenByte - 7;
                    if (pl < 0) pl = 0;
                    if (i + 6 + pl <= n) {
                        payload = new byte[pl];
                        System.arraycopy(bytes, i + 6, payload, 0, pl);
                        payloadLen = pl;
                        break;
                    }
                }
            }
        }
        if (payload == null) {
            // Fallback：整段即 payload（SDK 可能已拆掉 header）
            // 但若開頭仍是 F8 8F 則跳過 header 嘗試最後一次剝離
            if (n >= 6 && (bytes[0] & 0xFF) == 0xF8 && (bytes[1] & 0xFF) == 0x8F) {
                int lenByte = bytes[2] & 0xFF;
                int pl = lenByte - 7;
                if (pl > 0 && 6 + pl <= n) {
                    payload = new byte[pl];
                    System.arraycopy(bytes, 6, payload, 0, pl);
                    payloadLen = pl;
                } else {
                    payload = java.util.Arrays.copyOf(bytes, n);
                    payloadLen = n;
                }
            } else {
                payload = java.util.Arrays.copyOf(bytes, n);
                payloadLen = n;
            }
        }
        if (payloadLen == 0) return "(empty payload)";
        // 去掉尾部 0x00 padding
        int trim = payloadLen;
        while (trim > 0 && payload[trim - 1] == 0) trim--;
        if (trim == 0) return MainActivity.toHex(payload, payloadLen);
        // 先嘗試直接全可打印
        boolean allPrintable = true;
        for (int i = 0; i < trim; i++) {
            int b = payload[i] & 0xFF;
            if (b < 0x20 || b > 0x7E) { allPrintable = false; break; }
        }
        if (allPrintable) {
            String s = new String(payload, 0, trim, StandardCharsets.US_ASCII).trim();
            s = s.replaceAll("[^A-Za-z0-9._\\-]", "");
            if (!s.isEmpty()) return s;
        }
        // 兼容真機實測：payload 開頭夾帶 cmd(0x33) + length(0x00) 等非打印前綴
        // 掃描最長可打印連續段（例如 "ALPHA2Q-CHEST-B-V352-171031"）
        int bestStart = -1, bestLen = 0, curStart = -1;
        for (int i = 0; i <= trim; i++) {
            boolean printable = i < trim && (payload[i] & 0xFF) >= 0x20 && (payload[i] & 0xFF) <= 0x7E;
            if (printable) {
                if (curStart == -1) curStart = i;
            } else {
                if (curStart != -1) {
                    int curLen = i - curStart;
                    if (curLen > bestLen) { bestLen = curLen; bestStart = curStart; }
                    curStart = -1;
                }
            }
        }
        if (bestLen >= 3) {
            String s = new String(payload, bestStart, bestLen, StandardCharsets.US_ASCII).trim();
            s = s.replaceAll("[^A-Za-z0-9._\\-]", "");
            // 若最長段看起來像版本（含 V 或 - 或 . 或 ALPHA），直接返回
            if (s.length() >= 3 && (s.contains("V") || s.contains("-") || s.contains(".") || s.contains("ALPHA"))) {
                return s;
            }
            if (s.length() >= 4) return s;
        }
        // 二進制版本號：常見為 3-4 bytes 各為 major/minor/patch/build
        if (trim <= 8) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < trim; i++) {
                if (i > 0) sb.append('.');
                sb.append(payload[i] & 0xFF);
            }
            return sb.toString() + " (hex:" + MainActivity.toHex(payload, trim) + ")";
        }
        // 兜底：返回過濾後的 ASCII + hex 對照，方便日後診斷
        String filtered = new String(payload, 0, trim, StandardCharsets.US_ASCII).replaceAll("[^\\x20-\\x7E]", "").trim();
        if (!filtered.isEmpty() && filtered.length() >= 4) return filtered;
        return MainActivity.toHex(payload, trim);
    }

    /** 版本 query 成功後 publish 一條解釋 event（Event Log 用 0x33/0x39 對應版本）。 */
    private void publishFwVersion(String type, String version) {
        if (version == null || version.isEmpty()) return;
        EventBus.get().publish(type, "{\"version\":\"" + MainActivity.jsonSafe(version) + "\"}");
    }

    /**
     * 同步阻塞查詢胸口 MCU 真實韌體版本。
     * 必須在非主 thread 調用 (HttpServer worker thread)，否則 waitForInitComplete 會立刻返回。
     * @param timeoutMs 最多等多久 (建議 1500-2000ms)
     * @return 解碼後版本字串，失敗回 null
     */
    public String queryFirmwareVersion(long timeoutMs) {
        // pure-direct: 經 /dev/ttyS1 直發 cmd 51（舊 robot.chest_readFirmwareVersion 走 binder，已停用）。
        // 此方法已保證不在主 thread。
        if (!chestReady()) {
            Log.w(TAG, "queryFirmwareVersion: chest not ready (pure-direct)");
            return null;
        }
        CountDownLatch latch = new CountDownLatch(1);
        chestVersionLatch = latch;
        chestVersionRaw = null;
        chestVersionLen = 0;
        boolean sent = HardwareDirectManager.get(appContext).chest().readVersion();
        Log.i(TAG, "chest_readFirmwareVersion direct send -> " + sent);
        if (!sent) {
            chestVersionLatch = null;
            // Fallback：用標准長式 raw 幀直接發送 (F8 8F 07 00 00 33 3A ED)
            try {
                byte[] rawFrame = new byte[]{(byte)0xF8,(byte)0x8F,0x07,0x00,0x00,0x33,0x3A,(byte)0xED};
                CountDownLatch latch2 = new CountDownLatch(1);
                chestVersionLatch = latch2;
                boolean sent2 = HardwareDirectManager.get(appContext).chest().sendRaw(rawFrame);
                Log.i(TAG, "chest_sendRaw fallback send -> " + sent2);
                if (sent2) {
                    boolean ok2 = latch2.await(timeoutMs, TimeUnit.MILLISECONDS);
                    if (ok2 && chestVersionRaw != null) {
                        String v = parseVersionFrame(chestVersionRaw, chestVersionLen);
                        Log.i(TAG, "chest version (raw fallback) raw=" + MainActivity.toHex(chestVersionRaw,chestVersionLen) + " parsed=" + v);
                        publishFwVersion("chest_fw", v);
                        return v;
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "chest raw fallback failed", e);
            } finally {
                chestVersionLatch = null;
            }
            return null;
        }
        try {
            boolean ok = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            if (!ok) {
                Log.w(TAG, "queryFirmwareVersion timeout " + timeoutMs + "ms, try raw fallback");
                // timeout 仍無回覆，補一次 raw 幀再等半個週期
                chestVersionLatch = null;
                try {
                    byte[] rawFrame = new byte[]{(byte)0xF8,(byte)0x8F,0x07,0x00,0x00,0x33,0x3A,(byte)0xED};
                    CountDownLatch latch2 = new CountDownLatch(1);
                    chestVersionLatch = latch2;
                    chestVersionRaw = null; chestVersionLen = 0;
                    boolean sent2 = HardwareDirectManager.get(appContext).chest().sendRaw(rawFrame);
                    Log.i(TAG, "chest timeout raw fallback send -> " + sent2);
                    if (sent2) {
                        boolean ok2 = latch2.await(Math.max(800, timeoutMs/2), TimeUnit.MILLISECONDS);
                        if (ok2 && chestVersionRaw != null) {
                            String v2 = parseVersionFrame(chestVersionRaw, chestVersionLen);
                            Log.i(TAG, "chest version (timeout raw fallback) raw=" + MainActivity.toHex(chestVersionRaw,chestVersionLen) + " parsed=" + v2);
                            publishFwVersion("chest_fw", v2);
                            return v2;
                        }
                    }
                } catch (Exception e2) {
                    Log.w(TAG, "chest timeout raw fallback failed", e2);
                } finally {
                    chestVersionLatch = null;
                }
                return null;
            }
            if (chestVersionRaw == null) {
                Log.w(TAG, "queryFirmwareVersion latch counted but raw==null");
                return null;
            }
            String v = parseVersionFrame(chestVersionRaw, chestVersionLen);
            Log.i(TAG, "chest version raw=" + MainActivity.toHex(chestVersionRaw, chestVersionLen) + " parsed=" + v);
            publishFwVersion("chest_fw", v);
            return v;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            chestVersionLatch = null;
        }
    }

    /**
     * 同步阻塞查詢電池固件版本（胸 cmd 57 POWER_INFO，payload [3]）。
     * 官方 Alpha2Services VersionCollector 同款問法（iz：cmd 57 [3]，
     * 回覆 parseBatteryVersion 解析）。必須在非主 thread 調用。
     *
     * timeoutMs = 總等待預算。實測智能電池 UART 閒置一排會睡：首問多數沒有
     * 回覆，之後 2-3 秒內 poke 多幾下就睡醒（醒了之後一問即回）。所以
     * 期間每隔 ~0.9s 補發一次，醒即收工；不會死等一發。
     * @return 解碼後版本字串，失敗／超時回 null
     */
    public synchronized String queryBatteryVersion(long timeoutMs) {
        if (!chestReady()) {
            Log.w(TAG, "queryBatteryVersion: chest not ready (pure-direct)");
            return null;
        }
        long deadline = System.currentTimeMillis() + Math.max(800, timeoutMs);
        CountDownLatch latch = new CountDownLatch(1);
        batteryVerLatch = latch;
        batteryVerPayload = null;
        try {
            boolean got = false;
            int pokes = 0;
            while (!got && System.currentTimeMillis() < deadline) {
                boolean sent = HardwareDirectManager.get(appContext).chest().readBatteryVersion();
                pokes++;
                if (!sent) {
                    Log.w(TAG, "queryBatteryVersion: send failed (poke " + pokes + ")");
                    return null;
                }
                long remain = deadline - System.currentTimeMillis();
                if (remain > 0) {
                    got = latch.await(Math.min(900, remain), TimeUnit.MILLISECONDS);
                }
            }
            if (!got || batteryVerPayload == null) {
                Log.w(TAG, "queryBatteryVersion timeout " + timeoutMs + "ms after " + pokes + " poke(s) (no reply)");
                return null;
            }
            String v = parseBatteryVersion(batteryVerPayload, batteryVerPayload.length);
            Log.i(TAG, "battery version raw=" + MainActivity.toHex(batteryVerPayload, batteryVerPayload.length)
                    + " parsed=" + v + " (poke " + pokes + ")");
            publishFwVersion("battery_fw", v);
            return v;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            batteryVerLatch = null;
        }
    }

    /**
     * 電池診斷查詢 (cmd 0x39 [selector])。只收 1–6（唯讀）；7 係寫入 (0xE1)，拒絕。
     * @return 回覆入面 [39, 00, selector] 之後嘅 data bytes；null = 冇回覆。
     */
    public synchronized byte[] queryBatteryInfo(int selector, long timeoutMs) {
        if (selector < 1 || selector > 6 || !chestReady()) return null;
        long deadline = System.currentTimeMillis() + timeoutMs;
        try {
            while (System.currentTimeMillis() < deadline) {
                CountDownLatch latch = new CountDownLatch(1);
                batteryVerPayload = null;
                batteryVerLatch = latch;
                if (!HardwareDirectManager.get(appContext).chest()
                        .send(RobotWire.CHEST_POWER_INFO, new byte[]{(byte) selector})) return null;
                latch.await(900, TimeUnit.MILLISECONDS);
                byte[] p = batteryVerPayload;
                if (p != null && p.length >= 3 && (p[2] & 0xFF) == selector) {
                    return java.util.Arrays.copyOfRange(p, 3, p.length);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            batteryVerLatch = null;
        }
        return null;
    }

    /**
     * 解電池版本回覆 payload。實測真機 shape：payload = [57, 00(status), 03,
     * ASCII 版本…]（例如 39 00 03 "V1.5"）；官方 parseBatteryVersion 收的
     * 是剝了 cmd 的形 [00, 03, …]（bArr[1]==3 → 版本由 bArr[2] 起）。兩種
     * 都算同一個 start 檢查；非此形狀就掃最長可打印段兜底，最後 hex 兜底。
     */
    private static String parseBatteryVersion(byte[] payload, int plen) {
        if (payload == null || plen <= 0) return null;
        int start = 0;
        if (plen >= 3 && (payload[2] & 0xFF) == 3) start = 3;      // 本 app 形（含 cmd）
        else if (plen >= 2 && (payload[1] & 0xFF) == 3) start = 2; // 官方形（剝了 cmd）
        // 掃 start..plen 最長可打印連續段
        int bestStart = -1, bestLen = 0, curStart = -1;
        for (int i = start; i <= plen; i++) {
            boolean printable = i < plen && (payload[i] & 0xFF) >= 0x20 && (payload[i] & 0xFF) <= 0x7E;
            if (printable) {
                if (curStart == -1) curStart = i;
            } else {
                if (curStart != -1) {
                    int curLen = i - curStart;
                    if (curLen > bestLen) { bestLen = curLen; bestStart = curStart; }
                    curStart = -1;
                }
            }
        }
        if (bestLen >= 2) {
            String s = new String(payload, bestStart, bestLen, StandardCharsets.US_ASCII).trim();
            s = s.replaceAll("[^A-Za-z0-9._\\-]", "");
            if (!s.isEmpty()) return s;
        }
        return MainActivity.toHex(payload, plen);
    }

    /**
     * 單舵機實際讀取 (cmd 13 / 0x0d)，官方 PC tuner 同款問法。
     * 發送 f8 8f 08 05 00 0d &lt;id&gt; &lt;sum&gt; ed，阻塞等回覆。
     * @return signed 角度（BE16）；null = 超時或舵機回 error（無回授，
     * 如本機 5/6 號硬件壞）。此方法已保證不在主 thread。
     */
    public Integer queryServoAngle(int id, long timeoutMs) {
        synchronized (servoQueryLock) {
            return queryServoAngleLocked(id, timeoutMs);
        }
    }

    private Integer queryServoAngleLocked(int id, long timeoutMs) {
        if (id < ApiValidator.SERVO_ID_MIN || id > ApiValidator.SERVO_ID_MAX) return null;
        if (!chestReady()) {
            Log.w(TAG, "queryServoAngle: chest not ready (pure-direct)");
            return null;
        }
        CountDownLatch latch = new CountDownLatch(1);
        servoExpectId = id;
        servoValue = null;
        servoError = false;
        servoLatch = latch;
        boolean sent;
        try {
            sent = HardwareDirectManager.get(appContext).chest().readServo((byte) id);
        } catch (Exception e) {
            Log.w(TAG, "queryServoAngle send failed", e);
            servoLatch = null;
            return null;
        }
        Log.d(TAG, "queryServoAngle send id=" + id + " -> " + sent);
        if (!sent) {
            servoLatch = null;
            return null;
        }
        try {
            boolean ok = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            if (!ok) {
                Log.w(TAG, "queryServoAngle timeout id=" + id + " " + timeoutMs + "ms");
                return null;
            }
            if (servoError) {
                Log.i(TAG, "queryServoAngle id=" + id + " no feedback (servo error frame)");
                return null;
            }
            Log.d(TAG, "queryServoAngle id=" + id + " value=" + servoValue);
            return servoValue;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            servoLatch = null;
        }
    }

    /**
     * 單舵機絕對角度實際讀取 (cmd 6 / 0x06)，實機 verified。
     * 發送 f8 8f 08 00 00 06 &lt;id&gt; &lt;sum&gt; ed，阻塞等回覆
     * f8 8f 0b 00 00 06 00 &lt;id&gt; &lt;hi&gt; &lt;lo&gt; &lt;sum&gt; ed
     *（BE16 unsigned，與 servo/one 與單位；跟位實測誤差約 1°）。
     * 注意不是 cmd 13 那個 trim/偏差（那個不跟位）。發送沿用實測過的 00 00
     * 頭原幀（不用 port.send 的 05 00 頭，cmd 6 未驗證過那個形）。
     * @return 即時角度；null = 超時（暫未知有無短 error 幀，有待實測補）。
     * 此方法已保證不在主 thread。
     */
    public Integer queryServoAbsAngle(int id, long timeoutMs) {
        synchronized (servoQueryLock) {
            return queryServoAbsAngleLocked(id, timeoutMs);
        }
    }

    private Integer queryServoAbsAngleLocked(int id, long timeoutMs) {
        if (id < ApiValidator.SERVO_ID_MIN || id > ApiValidator.SERVO_ID_MAX) return null;
        // 舵機已關：不發 RX 查詢（這條 raw 幀不經 DirectChestController，要在這裡自己攔）。
        if (!com.ubtechinc.alpha.hardware.ServoEnableMask.isEnabled(id)) return null;
        if (!chestReady()) {
            Log.w(TAG, "queryServoAbsAngle: chest not ready (pure-direct)");
            return null;
        }
        CountDownLatch latch = new CountDownLatch(1);
        absAngleExpectId = id;
        absAngleValue = null;
        absAngleLatch = latch;
        boolean sent;
        try {
            int sum = (8 + 6 + id) & 0xFF;
            byte[] frame = new byte[]{(byte) 0xF8, (byte) 0x8F, 0x08, 0x00, 0x00,
                    0x06, (byte) id, (byte) sum, (byte) 0xED};
            sent = HardwareDirectManager.get(appContext).chest().sendRaw(frame);
        } catch (Exception e) {
            Log.w(TAG, "queryServoAbsAngle send failed", e);
            absAngleLatch = null;
            return null;
        }
        Log.d(TAG, "queryServoAbsAngle send id=" + id + " -> " + sent);
        if (!sent) {
            absAngleLatch = null;
            return null;
        }
        try {
            boolean ok = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            if (!ok) {
                Log.w(TAG, "queryServoAbsAngle timeout id=" + id + " " + timeoutMs + "ms");
                return null;
            }
            Log.d(TAG, "queryServoAbsAngle id=" + id + " value=" + absAngleValue);
            return absAngleValue;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            absAngleLatch = null;
        }
    }

    /**
     * 跌倒專用快速放鬆：對每顆啟用中的舵機發一發 cmd6（firmware 行為：讀會令該顆脫力），
     * <b>不等回覆</b>、不取 servoQueryLock，只在幀與幀之間留 {@code gapMs} 給胸板 MCU 消化。
     * 舊 relaxAllServos 逐顆阻塞等回覆（每顆最多 150ms＋重試 150ms），最壞要幾秒；這個版本
     * 理論上 22 顆 × gapMs 就夠。回傳成功寫出的幀數（只代表有發出去，不代表舵機已確認脫力——
     * 所以呼叫方會再補發一輪）。不可以在主 thread 叫（會 sleep）。
     *
     * @param gapMs 幀間隔（毫秒，0＝連發）；實機如果見到有舵機沒有鬆，加大這個值。
     * @param failedOut 收集 sendRaw 失敗的 id（CSV）
     */
    public int relaxAllNoWait(long gapMs, boolean tryBroadcast, StringBuilder failedOut) {
        if (!chestReady()) {
            Log.w(TAG, "relaxAllNoWait: chest not ready");
            return 0;
        }
        absAngleDrainUntilMs = android.os.SystemClock.elapsedRealtime() + 1000;
        // 實驗：一幀廣播放鬆全部（repo／文件沒有任何廣播 id 的記載，要實機驗證先打開）。
        if (tryBroadcast && RELAX_BROADCAST_ID >= 0
                && RELAX_IDS.length >= com.ubtechinc.alpha.hardware.ServoEnableMask.COUNT) {
            try {
                int sum = (8 + 6 + RELAX_BROADCAST_ID) & 0xFF;
                byte[] frame = new byte[]{(byte) 0xF8, (byte) 0x8F, 0x08, 0x00, 0x00,
                        0x06, (byte) RELAX_BROADCAST_ID, (byte) sum, (byte) 0xED};
                if (HardwareDirectManager.get(appContext).chest().sendRaw(frame)) {
                    absAngleDrainUntilMs = android.os.SystemClock.elapsedRealtime() + 500;
                    Log.i(TAG, "relaxAllNoWait: broadcast cmd6 id=" + RELAX_BROADCAST_ID);
                    int n = 0;
                    for (int id = 1; id <= com.ubtechinc.alpha.hardware.ServoEnableMask.COUNT; id++) {
                        if (com.ubtechinc.alpha.hardware.ServoEnableMask.isEnabled(id)) n++;
                    }
                    return n;  // 第二輪（逐顆）會補發確認
                }
            } catch (Exception e) {
                Log.w(TAG, "relaxAllNoWait broadcast failed, fall back to per-servo", e);
            }
        }
        int sent = 0;
        for (int id = 1; id <= com.ubtechinc.alpha.hardware.ServoEnableMask.COUNT; id++) {
            if (!isRelaxId(id)) continue;
            if (!com.ubtechinc.alpha.hardware.ServoEnableMask.isEnabled(id)) continue;
            boolean ok;
            try {
                int sum = (8 + 6 + id) & 0xFF;
                byte[] frame = new byte[]{(byte) 0xF8, (byte) 0x8F, 0x08, 0x00, 0x00,
                        0x06, (byte) id, (byte) sum, (byte) 0xED};
                ok = HardwareDirectManager.get(appContext).chest().sendRaw(frame);
            } catch (Exception e) {
                Log.w(TAG, "relaxAllNoWait send failed id=" + id, e);
                ok = false;
            }
            if (ok) {
                sent++;
            } else {
                if (failedOut.length() > 0) failedOut.append(',');
                failedOut.append(id);
            }
            if (gapMs > 0) {
                try {
                    Thread.sleep(gapMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        absAngleDrainUntilMs = android.os.SystemClock.elapsedRealtime() + 500;
        return sent;
    }

    /**
     * 單舵機回讀角度 (cmd 23 / 0x17)，PC 工具「讀角度 6」同款問法。
     * 發送 f8 8f 08 00 00 17 &lt;id&gt; &lt;sum&gt; ed（00 00 頭原幀，與 0x06
     * 一字不差只換 cmd byte；0x06 用這個形實測得，0x17 未驗證過），阻塞等回覆
     * f8 8f 0b 00 00 17 00 &lt;id&gt; &lt;hi&gt; &lt;lo&gt; &lt;sum&gt; ed
     *（BE16 unsigned，與 servo/one 與單位；跟 0x06 一樣不保證）。
     * 注意：0x17 讀會不會鬆舵機（0x06 會）未知——首版純讀不寫回，實測看住部機先。
     * @return 即時角度；null = 超時（回覆形狀／短 error 幀如與 0x06 不同，logcat 有原幀可對）。
     * 此方法已保證不在主 thread。
     */
    public Integer queryServoBackAngle(int id, long timeoutMs) {
        synchronized (servoQueryLock) {
            return queryServoBackAngleLocked(id, timeoutMs);
        }
    }

    private Integer queryServoBackAngleLocked(int id, long timeoutMs) {
        if (id < ApiValidator.SERVO_ID_MIN || id > ApiValidator.SERVO_ID_MAX) return null;
        // 舵機已關：不發 RX 查詢（這條 raw 幀不經 DirectChestController，要在這裡自己攔）。
        if (!com.ubtechinc.alpha.hardware.ServoEnableMask.isEnabled(id)) return null;
        if (!chestReady()) {
            Log.w(TAG, "queryServoBackAngle: chest not ready (pure-direct)");
            return null;
        }
        CountDownLatch latch = new CountDownLatch(1);
        backAngleExpectId = id;
        backAngleValue = null;
        backAngleLatch = latch;
        boolean sent;
        try {
            int sum = (8 + 23 + id) & 0xFF;
            byte[] frame = new byte[]{(byte) 0xF8, (byte) 0x8F, 0x08, 0x00, 0x00,
                    (byte) 23, (byte) id, (byte) sum, (byte) 0xED};
            sent = HardwareDirectManager.get(appContext).chest().sendRaw(frame);
        } catch (Exception e) {
            Log.w(TAG, "queryServoBackAngle send failed", e);
            backAngleLatch = null;
            return null;
        }
        Log.d(TAG, "queryServoBackAngle send id=" + id + " -> " + sent);
        if (!sent) {
            backAngleLatch = null;
            return null;
        }
        try {
            boolean ok = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            if (!ok) {
                Log.w(TAG, "queryServoBackAngle timeout id=" + id + " " + timeoutMs + "ms");
                return null;
            }
            Log.d(TAG, "queryServoBackAngle id=" + id + " value=" + backAngleValue);
            return backAngleValue;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            backAngleLatch = null;
        }
    }

    /**
     * 寫舵機 trim/偏差 (cmd 12)，官方 PC tuner 同款。
     * 發送 f8 8f 0a 05 00 0c &lt;id&gt; &lt;hi&gt; &lt;lo&gt; &lt;sum&gt; ed，
     * 阻塞等 MCU 回覆。
     * @return TRUE = MCU 回 OK；FALSE = 該軸回 error 幀（ definitive NAK，
     * 如本機 5/6 號）；null = 超時／發送失敗（機身官方 service 爭吃回覆 bytes
     * 時常見，調用方應該重試）。注意寫入掉電保持（chest EEPROM）——調用方
     * 必須經用戶明確寫入動作。此方法已保證不在主 thread。
     */
    public Boolean writeServoTrim(int id, int trim, long timeoutMs) {
        synchronized (servoQueryLock) {
            return writeServoTrimLocked(id, trim, timeoutMs);
        }
    }

    private Boolean writeServoTrimLocked(int id, int trim, long timeoutMs) {
        if (id < ApiValidator.SERVO_ID_MIN || id > ApiValidator.SERVO_ID_MAX) return null;
        if (!chestReady()) {
            Log.w(TAG, "writeServoTrim: chest not ready (pure-direct)");
            return null;
        }
        CountDownLatch latch = new CountDownLatch(1);
        trimExpectId = id;
        trimOk = null;
        trimLatch = latch;
        boolean sent;
        try {
            sent = HardwareDirectManager.get(appContext).chest().writeServoTrim((byte) id, trim);
        } catch (Exception e) {
            Log.w(TAG, "writeServoTrim send failed", e);
            trimLatch = null;
            return null;
        }
        Log.i(TAG, "writeServoTrim send id=" + id + " trim=" + trim + " -> " + sent);
        if (!sent) {
            trimLatch = null;
            return null;
        }
        try {
            boolean ok = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            if (!ok) {
                Log.w(TAG, "writeServoTrim timeout id=" + id + " " + timeoutMs + "ms");
                return null;
            }
            Log.i(TAG, "writeServoTrim id=" + id + " ack=" + trimOk);
            if (trimOk == null) return null;
            return trimOk;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            trimLatch = null;
        }
    }

    /**
     * UUID/SN 直讀回覆是否為 cmd 55 幀 (CHEST_READ_SID_EEPROM)。
     * 與 isVersionFrame 的掃描邏輯, 認標準 F8 8F 長式幀的 cmd byte (i+5)。
     * 已剝頭只剩 payload 的情況由外層 fallback (payload[0]==55) 覆蓋。
     */
    /**
     * 修改舵機 ID（cmd 10，payload [oldId][newId]）。
     * 線上幀：F8 8F 09 05 00 0A old new SUM ED（SUM 包含 LEN）。
     * 單次傳送，不重試：若第一次傳送成功但 ACK 遺失，重試就會對到過期的舊 ID。
     * 呼叫端將逾時回報為未知。
     * @return TRUE = MCU ACK 正常；FALSE = MCU NAK；null = 逾時／傳送失敗。
     */
    public Boolean modifyServoId(int oldId, int newId, long timeoutMs) {
        if (oldId < ApiValidator.SERVO_ID_MIN || oldId > ApiValidator.SERVO_ID_MAX) return null;
        if (newId < ApiValidator.SERVO_ID_MIN || newId > ApiValidator.SERVO_ID_MAX) return null;
        if (!chestReady()) {
            android.util.Log.w(TAG, "modifyServoId: chest not ready (pure-direct)");
            return null;
        }
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        modifyIdOk = null;
        modifyIdLatch = latch;
        boolean sent;
        try {
            sent = com.ubtechinc.alpha.hardware.HardwareDirectManager.get(appContext).chest()
                    .modifyServoId((byte) oldId, (byte) newId);
        } catch (Exception e) {
            android.util.Log.w(TAG, "modifyServoId send failed", e);
            modifyIdLatch = null;
            return null;
        }
        android.util.Log.i(TAG, "modifyServoId send " + oldId + "->" + newId + " -> " + sent);
        if (!sent) {
            modifyIdLatch = null;
            return null;
        }
        try {
            boolean ok = latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!ok) {
                android.util.Log.w(TAG, "modifyServoId timeout " + oldId + "->" + newId);
                return null;
            }
            android.util.Log.i(TAG, "modifyServoId " + oldId + "->" + newId + " ack=" + modifyIdOk);
            if (modifyIdOk == null) return null;
            return modifyIdOk;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            modifyIdLatch = null;
        }
    }

    /**
     * 讀取單一舵機的韌體版本（cmd 14，payload [id]）。
     * 純讀取，不碰 EEPROM。回覆格式尚未驗證——此方法回傳原始回覆 payload（複
     * 本），讓呼叫端解析／顯示 rawHex 加上盡力而為的 ASCII。第一次真機讀取應
     * 先對照 logcat 的 RX 幀，再信任解析出的字串。
     * @return 原始回覆 payload（payload[0]==14），逾時／傳送失敗則為 null。
     */
    public byte[] queryMotorVersionRaw(int id, long timeoutMs) {
        if (id < ApiValidator.SERVO_ID_MIN || id > ApiValidator.SERVO_ID_MAX) return null;
        if (!chestReady()) {
            android.util.Log.w(TAG, "queryMotorVersionRaw: chest not ready (pure-direct)");
            return null;
        }
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        motorVerPayload = null;
        motorVerLatch = latch;
        boolean sent;
        try {
            sent = com.ubtechinc.alpha.hardware.HardwareDirectManager.get(appContext).chest()
                    .readMotorVersion((byte) id);
        } catch (Exception e) {
            android.util.Log.w(TAG, "queryMotorVersionRaw send failed", e);
            motorVerLatch = null;
            return null;
        }
        android.util.Log.i(TAG, "queryMotorVersionRaw send id=" + id + " -> " + sent);
        if (!sent) {
            motorVerLatch = null;
            return null;
        }
        try {
            boolean ok = latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!ok) {
                android.util.Log.w(TAG, "queryMotorVersionRaw timeout id=" + id);
                return null;
            }
            byte[] got = motorVerPayload;
            android.util.Log.i(TAG, "queryMotorVersionRaw id=" + id
                    + " raw=" + (got != null ? MainActivity.toHex(got, got.length) : "null"));
            return got != null ? java.util.Arrays.copyOf(got, got.length) : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            motorVerLatch = null;
        }
    }

    /**
     * 讀取單一舵機的硬體資訊（cmd 33，payload [id]）。
     * 純讀取，不碰 EEPROM。回覆格式尚未驗證——此方法回傳原始回覆 payload（複
     * 本），讓呼叫端解析／顯示 rawHex 加上盡力而為的 ASCII。
     * @return 原始回覆 payload（payload[0]==33），逾時／傳送失敗則為 null。
     */
    public byte[] queryMotorHardwareRaw(int id, long timeoutMs) {
        if (id < ApiValidator.SERVO_ID_MIN || id > ApiValidator.SERVO_ID_MAX) return null;
        if (!chestReady()) {
            android.util.Log.w(TAG, "queryMotorHardwareRaw: chest not ready (pure-direct)");
            return null;
        }
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        motorHwPayload = null;
        motorHwLatch = latch;
        boolean sent;
        try {
            sent = com.ubtechinc.alpha.hardware.HardwareDirectManager.get(appContext).chest()
                    .readMotorHardware((byte) id);
        } catch (Exception e) {
            android.util.Log.w(TAG, "queryMotorHardwareRaw send failed", e);
            motorHwLatch = null;
            return null;
        }
        android.util.Log.i(TAG, "queryMotorHardwareRaw send id=" + id + " -> " + sent);
        if (!sent) {
            motorHwLatch = null;
            return null;
        }
        try {
            boolean ok = latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!ok) {
                android.util.Log.w(TAG, "queryMotorHardwareRaw timeout id=" + id);
                return null;
            }
            byte[] got = motorHwPayload;
            android.util.Log.i(TAG, "queryMotorHardwareRaw id=" + id
                    + " raw=" + (got != null ? MainActivity.toHex(got, got.length) : "null"));
            return got != null ? java.util.Arrays.copyOf(got, got.length) : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            motorHwLatch = null;
        }
    }

    private static boolean isUuidFrame(byte[] bytes, int len) {
        if (bytes == null || len < 8) return false;
        int n = Math.min(len, bytes.length);
        for (int i = 0; i + 5 < n; i++) {
            if ((bytes[i] & 0xFF) == 0xF8 && (bytes[i + 1] & 0xFF) == 0x8F) {
                if (i + 5 >= n) continue;
                if (bytes[i + 5] == RobotWire.CHEST_READ_SID_EEPROM) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 從 cmd 55 回覆幀抽出 SN/UUID 字串。
     * 實機證據 (見 misc/set_uuid comment 的 hex dump
     * "f8 8f 28 01 00 37 00 42 41 ... 00 00...00 3c ed"): 標準長式幀,
     * cmd=0x37 後的 payload = [flag byte 0x00] + SN ASCII + 0x00 padding。
     * 解碼和 RobotEventReceiver.decodeUuidExtra / 舊 broadcast 路徑完全一致:
     * ASCII 解碼 -> 切掉第一個 \0 之後的東西 -> 白名單只留英數/-/_ (蓋掉舊 SN
     * 較長時殘留的非零垃圾 byte)。
     * 找不到 cmd 55 幀 / 洗完是空字串就回 null。
     */
    private static String parseRobotUuidFrame(byte[] bytes, int len) {
        if (bytes == null || len <= 0) return null;
        int n = Math.min(len, bytes.length);
        byte[] snBytes = null;
        for (int i = 0; i + 5 < n; i++) {
            if ((bytes[i] & 0xFF) == 0xF8 && (bytes[i + 1] & 0xFF) == 0x8F) {
                if (i + 5 >= n) continue;
                if (bytes[i + 5] != RobotWire.CHEST_READ_SID_EEPROM) continue;
                int lenByte = bytes[i + 2] & 0xFF;
                int pl = lenByte - 7;
                if (pl < 0) pl = 0;
                if (i + 6 + pl <= n) {
                    snBytes = new byte[pl];
                    System.arraycopy(bytes, i + 6, snBytes, 0, pl);
                    break;
                }
            }
        }
        if (snBytes == null) {
            // Fallback: 已剝頭的 payload (bytes[0] 即 cmd, 見 stripSerialFrame /
            // 舊 AIDL onListenSerialPortRcvData 格式)。
            byte[] payload = MainActivity.stripSerialFrame(bytes);
            if (payload != null && payload.length >= 1
                    && payload[0] == RobotWire.CHEST_READ_SID_EEPROM) {
                snBytes = java.util.Arrays.copyOfRange(payload, 1, payload.length);
            } else if (n >= 1 && bytes[0] == RobotWire.CHEST_READ_SID_EEPROM) {
                snBytes = java.util.Arrays.copyOfRange(bytes, 1, n);
            }
        }
        if (snBytes == null || snBytes.length == 0) return null;
        String s;
        try {
            s = new String(snBytes, StandardCharsets.US_ASCII);
        } catch (Exception e) {
            return null;
        }
        // 實測修正 (logcat 真幀 f8 8f 28 00 00 37 00 42 41...):
        // payload 第一個 byte 是 flag 0x00, 舊寫法 indexOf('\0') 切第一個 \0
        // 會切出空字串 -> 回 null ->「無法讀取 uuid」。先跳過開頭的 flag/padding
        // (SN 合法字元只有英數/-/_), 再切第一個 \0 之後的尾部 padding, 最後白名單
        // 過濾。注意尾段可能有非零殘留 (舊 SN 較長時): 白名單留不到它們, 完整值照
        // 顯示由用戶對實體貼紙核對 (見 misc/request_uuid 的 log)。
        int start = 0;
        while (start < s.length() && !isUuidChar(s.charAt(start))) start++;
        s = s.substring(start);
        int cut = s.indexOf('\0');
        if (cut >= 0) {
            s = s.substring(0, cut);
        }
        s = s.replaceAll("[^A-Za-z0-9\\-_]", "").trim();
        return s.isEmpty() ? null : s;
    }

    /** SN/UUID 合法字元 (見 misc/set_uuid 輸入驗證): 英數/-/_ 。 */
    private static boolean isUuidChar(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '-' || c == '_';
    }

    /** 已知 SN 版式 (實機貼紙 + uuidGenerateRandom 範圍): BAF006UBT + 8 digits。 */
    private static final java.util.regex.Pattern KNOWN_SN_PATTERN =
            java.util.regex.Pattern.compile("BAF006UBT\\d{8}");

    /**
     * 斬走 EEPROM 尾段非零殘留, 只留真 SN。
     * 背景: 用戶已對實體貼紙確認, 真 SN 是 17 字 "BAF006UBT10000001",
     * 讀回來 31 字尾段 "yy44567oumamae" 是舊長 SN 被短 SN 蓋過之後的殘留
     * (EEPROM 欄位定長, 寫多少 byte 就蓋多少, 其餘不動)。規則按優先序:
     * 1) preferredLen (本 App 上次 set_uuid 寫入長度, 有記錄就最準);
     * 2) BAF006UBT+8digits 版式對中就取該段;
     * 3) UBTech SN 全大寫+數字, 第一個小寫字母起即殘留 (截完要有 >=8 字,
     *    否則當 SN 本身含小寫, 回全串不斬);
     * 4) 什麼都對不中就回全串 (寧願顯示多不顯示少)。
     * 回 null 只代表輸入本身空/全非法。
     */
    static String truncateUuidTail(String s, int preferredLen) {
        if (s == null || s.isEmpty()) return null;
        if (preferredLen >= 1 && preferredLen <= 31 && s.length() > preferredLen) {
            String t = s.substring(0, preferredLen).trim();
            if (!t.isEmpty()) return t;
        }
        java.util.regex.Matcher m = KNOWN_SN_PATTERN.matcher(s);
        if (m.find()) return m.group();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 'a' && c <= 'z') {
                String t = s.substring(0, i).replaceAll("[^A-Za-z0-9\\-_]", "").trim();
                if (t.length() >= 8) return t;
                break;
            }
        }
        return s;
    }

    /**
     * 同步阻塞查詢胸口 EEPROM 的 SN/UUID (pure-direct)。
     * 機身已無 alpha2services, requestRobotUUID() 的 broadcast
     * 發出去永遠無人回覆 "com.ubtechinc.robot_uuid.info",
     * 這就是「無法讀取 uuid」的根因。
     * 必須在非主 thread 調用 (HttpServer worker thread), 和
     * queryFirmwareVersion() 同一個約束。
     * @param timeoutMs 最多等多久 (建議 2000ms)
     * @return 乾淨 SN 字串, 失敗回 null
     */
    public String queryRobotUuid(long timeoutMs) {
        if (!chestReady()) {
            Log.w(TAG, "queryRobotUuid: chest not ready (pure-direct)");
            return null;
        }
        CountDownLatch latch = new CountDownLatch(1);
        chestUuidLatch = latch;
        chestUuidRaw = null;
        chestUuidLen = 0;
        boolean sent;
        try {
            sent = HardwareDirectManager.get(appContext).chest().readSidEeprom();
        } catch (Exception e) {
            Log.w(TAG, "queryRobotUuid send failed", e);
            chestUuidLatch = null;
            return null;
        }
        Log.i(TAG, "chest_readSidEeprom direct send -> " + sent);
        if (!sent) {
            chestUuidLatch = null;
            return null;
        }
        try {
            boolean ok = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            if (!ok) {
                Log.w(TAG, "queryRobotUuid timeout " + timeoutMs + "ms");
                return null;
            }
            if (chestUuidRaw == null) {
                Log.w(TAG, "queryRobotUuid latch counted but raw==null");
                return null;
            }
            String uuid = parseRobotUuidFrame(chestUuidRaw, chestUuidLen);
            // 斬尾 (見 truncateUuidTail) + 記 log 對照: raw 是全幀 hex,
            // parsed 是截完的真 SN。
            if (uuid != null) {
                int prefLen = -1;
                try {
                    prefLen = appContext.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
                            .getInt(PREF_UUID_WRITTEN_LEN, -1);
                } catch (Throwable ignore) {
                }
                uuid = truncateUuidTail(uuid, prefLen);
            }
            Log.d(TAG, "chest uuid raw=" + MainActivity.toHex(chestUuidRaw, chestUuidLen) + " parsed=" + maskUuid(uuid));
            return uuid;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            chestUuidLatch = null;
        }
    }

    public HttpServer.ApiResponse requestUuidResponse() {
        // 機身已無 alpha2services, requestRobotUUID broadcast 永遠無人回覆
        // "com.ubtechinc.robot_uuid.info", UI 會永久停在「查詢中」。
        // 改走 pure-direct: 經 /dev/ttyS1 直發 cmd 55 讀 chest EEPROM,
        // 同步等回覆 (HttpServer worker thread, 可阻塞, 與版本查詢一樣),
        // 讀到即經 EventBus 發 robot_uuid (舊 WS 路徑, 前端不用改) +
        // HTTP response 順手附帶 uuid (新 fallback, 前端直接用, 不用等 WS)。
        // 舊 broadcast 照發 (向後相容, 有朝一日裝回 alpha2services 都不會壞)。
        try {
            robot.requestRobotUUID();
        } catch (Throwable ignore) {
        }
        String uuid = queryRobotUuid(2000);
        if (uuid != null && !uuid.isEmpty()) {
            EventBus.get().publish("robot_uuid", "{\"uuid\":\"" + MainActivity.jsonSafe(uuid) + "\"}");
            return HttpServer.ApiResponse.ok(
                    "{\"ok\":true,\"uuid\":\"" + MainActivity.jsonSafe(uuid) + "\"}");
        }
        // 分辨 timeout (完全無回幀) 與 parse 失敗 (有回幀但洗不出
        // 字串), 後者連 raw hex 一起回, 等 logcat/前端可以直接對。
        String diag = "";
        try {
            byte[] uuidRaw = getLastUuidRaw();
            if (uuidRaw != null) {
                diag = " raw=" + MainActivity.toHex(uuidRaw, uuidRaw.length);
            }
        } catch (Throwable ignore) {
        }
        Log.w(TAG, "misc/request_uuid direct read failed (chest cmd 55)." + diag);
        EventBus.get().publish("robot_uuid", "{\"uuid\":null}");
        return HttpServer.ApiResponse.ok(
                "{\"ok\":false,\"error\":\"uuid read failed - chest cmd 55"
                        + MainActivity.jsonSafe(diag) + "\"}");
    }

    public HttpServer.ApiResponse setUuidResponse(Map<String, String> query) {
        // 更改機械人 ID (chest EEPROM SN 欄位)。格式由
        // 實機逆向 + 實測確認: cmd=54 (0x36), payload = 新 SN 的 ASCII bytes
        // (寫多少個 byte 就多少個, 其餘補 0), wire frame
        // F8 8F <7+n> 00 00 36 <sn...> <sum> ED, sum=(len+0x36+Σsn)&0xFF。
        //
        // 尾隨 \0 是 logcat/String 渲染效果, 不代表 EEPROM 有垃圾殘留，
        // 不要在寫入側自己 padding 到定長——太長 payload 會令 firmware
        // 將 len byte 當大，讀回欄位長度跟著變。
        // 實測補充: 「讀出來很乾淨」只適用舊 SN 未動過的情況。
        // 真幀 (f8 8f 28 00 00 37 00 42 41 46...6f 75 6d 61 6d 61 65 00 0c ed)
        // 證實: 曾經寫入較短 SN (17B "BAF006UBT10000001") 蓋過較長舊值之後,
        // 尾段會有 14 bytes 非零殘留 ("yy44567oumamae"), 不是 0x00 padding。
        // 所以讀取側不可以靠 \0 cut; 截尾規則見 truncateUuidTail (用戶已對
        // 實體貼紙確認真 SN 是 17 字, 尾段小寫殘留要斬走才是正確綁定 ID)。
        // 寫入格式是 [len byte]+SN, 沒有 terminator 沒有 padding,
        // 經實機驗證過的正確格式。
        String v = ApiValidator.requireUuidValue(query);
        byte[] sn = v.getBytes(StandardCharsets.US_ASCII);
        // payload 格式實測確認是 [長度byte] + SN ASCII bytes — 沒有
        // terminator 沒有 padding! 讀取幾個 byte 是依這個 len byte 決定 (正常機
        // 讀出來是乾乾淨僅 N 字元 + firmware 自己 EEPROM 欄位的 0x00
        // padding, 不會有非零尾隨 bytes)。
        // checksum 包 LEN byte (7 + payload 總長) + cmd + Σpayload。
        byte[] payload = new byte[sn.length + 1];
        payload[0] = (byte) sn.length;
        System.arraycopy(sn, 0, payload, 1, sn.length);
        int sum = (7 + payload.length + 54) & 0xFF;
        for (byte b : payload) sum = (sum + (b & 0xFF)) & 0xFF;
        byte[] frame = new byte[payload.length + 9];
        frame[0] = (byte) 0xF8;
        frame[1] = (byte) 0x8F;
        frame[2] = (byte) (7 + payload.length);
        frame[3] = 0x00;
        frame[4] = 0x00;
        frame[5] = 54;
        System.arraycopy(payload, 0, frame, 6, payload.length);
        frame[6 + payload.length] = (byte) sum;
        frame[7 + payload.length] = (byte) 0xED;
        // pure-direct: 經 /dev/ttyS1 直發（舊 robot.chest_sendRawData 走 binder，已停用）。
        boolean sent = HardwareDirectManager.get(appContext).chest().sendRaw(frame);
        UbxErrorCode.API_ERROR_CODE code = MainActivity.directCode(sent);
        Log.d(TAG, "set_uuid -> " + maskUuid(v) + " (" + sn.length + "B) " + code.name());
        // 寫完不要立即 request_uuid —— alpha2services/firmware
        // 會 cache 開機讀到的 SN, 立即讀回來多數是舊值, 經 robot_uuid event
        // 覆蓋前端剛才樂觀顯示的新值, 看來好像寫入失敗 (見 app-accel.js
        // uuidWriteNew() 已經樂觀顯示新值 + 提示要重啟, 那個才是正確流程)。
        // 直接不再叫 request, 等用戶重啟後才 request_uuid 讀新值。
        // 記下今次寫入長度, 下次讀回截尾用 (見 truncateUuidTail
        // 規則 1) - 只在發送成功先記。
        if (code == UbxErrorCode.API_ERROR_CODE.API_ERROR_SUCCEED) {
            try {
                appContext.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE).edit()
                        .putInt(PREF_UUID_WRITTEN_LEN, sn.length).apply();
            } catch (Throwable ignore) {
            }
        }
        return HttpServer.ApiResponse.ok(
                "{\"ok\":" + (code == UbxErrorCode.API_ERROR_CODE.API_ERROR_SUCCEED) + "}");
    }

    /** log 脫敏：UUID 是綁定 ID，只留頭尾各 4 字。 */
    static String maskUuid(String uuid) {
        if (uuid == null) return "null";
        if (uuid.length() <= 10) return "***(" + uuid.length() + "B)";
        return uuid.substring(0, 4) + "…" + uuid.substring(uuid.length() - 4);
    }
}



