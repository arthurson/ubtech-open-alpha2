package com.ubtechinc.alpha.hardware;

// 2026-09: StaticValue/DeveloperPacketData 已由 ubtechalpha2robot module 搬入
// 本 package (RobotWire/DeveloperPacketData)，不再依賴 SDK。

/**
 * 胸板 MCU 的直驅封裝：舵機、聲納、PIR、固件升級。
 * 協議來自 1.1.7.3.20 的 StaticValue + AIDL_REFERENCE 第5章，
 * 但走 DirectSerialPort 而不是 Alpha2SerialServiceUtil 的 binder。
 * 正常中文注釋：便於後續維護。
 */
public final class DirectChestController {
    private final DirectSerialPort port;

    public DirectChestController(DirectSerialPort port) { this.port = port; }

    /** 0-255 鉗位（防靜默截 byte wrap 猛扯舵機）。 */
    private static int clampAngle(int v) {
        if (v < 0) { android.util.Log.w("DirectChest", "angle clamp 0 (was " + v + ")"); return 0; }
        if (v > 255) { android.util.Log.w("DirectChest", "angle clamp 255 (was " + v + ")"); return 255; }
        return v;
    }

    /** time 20-32767 鉗位（spec 上限，見 servo/one）。 */
    private static short clampTime(int time) {
        if (time < 20) return 20;
        if (time > 32767) return 32767;
        return (short) time;
    }

    /** 0-255 靜默鉗位（聲納／群舵機用，不 log）。 */
    private static int clampByte(int v) {
        if (v < 0) return 0;
        if (v > 255) return 255;
        return v;
    }

    public boolean open() { return port.open(); }
    public void close() { port.close(); }
    public boolean isAvailable() { return port.isAvailable(); }
    /** 高頻控制（policy fast 模式）時關閉每幀 TX log。 */
    public void setQuietTx(boolean quiet) { port.setQuietTx(quiet); }
    public void setFrameListener(DirectSerialPort.OnFrameListener l) { port.addListener(l); }

    /** 單舵機：用本 package 的 DeveloperPacketData 打包，保持與原廠完全一致 */
    public boolean setSingleServo(byte id, int angle, short time) {
        if (id < 1 || id > 22) return false;
        if (MotionLock.refusesTx()) return false; // 低電量運動鎖
        // 舵機已關：不發 TX（見 ServoEnableMask）。
        if (!ServoEnableMask.isEnabled(id)) return false;
        // 角度單位與 servo/one 一致（0-255；MCP schema 與 spec 上限）：不鉗位直接
        // 截 byte 會 wrap 猛扯。time 照舊下限 20，上限跟 spec 32767。
        angle = clampAngle(angle);
        time = clampTime(time);
        DeveloperPacketData p = new DeveloperPacketData(5);
        p.putByte(id);
        p.putByte((byte) ((angle >> 8) & 0xFF));
        p.putByte((byte) (angle & 0xFF));
        p.putShort_(time);
        return port.send(RobotWire.CHES_CMD_MOTORANGLE, p.getBuffer());
    }

    /**
     * 動作播放幀（跳舞/.ubx）：固定 cmd 3，payload [20軸byte + short time]。
     * 官方 1.1.7.3 {@code PlayMotorBlockData} 都是 cmd 3，兩代胸板一致；
     * 5-mic 實機亦證實 cmd 3 會動。
     * 兼容 20 或 22 軸：22 時前 20 走 cmd3，21/22 各補一發 cmd05（與 time）。
     */
    public boolean playAllServos(int[] angles, short time) {
        return sendAllServos(angles, time, RobotWire.CHEST_CMD_SENDMOTOR);
    }

    /**
     * 伺服頁「全組」/ 開機站姿：payload 與動作幀，但 command 按版本分：
     * 5-mic 用 cmd 3（本 repo 5-mic 實測 cmd 52 有 ACK 不動）；
     * 2-mic 用官方 0x34（cmd 52）——官方 Alpha2RobotApi.sendFreeAngle 與
     * AlphaMainSeviceImpl.robotStandup 原文，舊胸板行這個。
     * 單舵機微調一律 cmd 5（setSingleServo）。
     */
    public boolean setAllServos(int[] angles, short time) {
        byte cmd = HardwareVersion.is2Mic()
                ? RobotWire.CHEST_SET_ALL_ANGLE      // 2-mic 官方 0x34
                : RobotWire.CHEST_CMD_SENDMOTOR;     // 5-mic 實測會動的 cmd 3
        return sendAllServos(angles, time, cmd);
    }

    private boolean sendAllServos(int[] angles, short time, byte cmd) {
        if (angles == null || (angles.length != 20 && angles.length != 22)) return false;
        if (MotionLock.refusesTx()) return false; // 低電量運動鎖
        time = clampTime(time);
        if (!ServoEnableMask.allCoreEnabled()) {
            // 1-20 有舵機關了：cmd3/52 全幀會連關了那個一起寫，所以改為逐粒 cmd05，
            // 只發已啟用的軸（與 time；幀之間有串口序列，動作略有先後）。
            boolean any = false, ok = true;
            for (int i = 0; i < angles.length; i++) {
                int id = i + 1;
                if (!ServoEnableMask.isEnabled(id)) continue;
                any = true;
                ok &= setSingleServo((byte) id, angles[i], time);
            }
            return any && ok;
        }
        int[] first20 = angles.length == 20 ? angles : java.util.Arrays.copyOf(angles, 20);
        DeveloperPacketData p = new DeveloperPacketData(22);
        for (int a : first20) {
            p.putByte((byte) clampByte(a));
        }
        p.putShort_(time);
        boolean ok = port.send(cmd, p.getBuffer());
        if (angles.length == 22) {
            // 21/22 各自按啟用狀態發；關了就跳過（不當失敗）。
            boolean ok21 = !ServoEnableMask.isEnabled(21) || setSingleServo((byte) 21, angles[20], time);
            boolean ok22 = !ServoEnableMask.isEnabled(22) || setSingleServo((byte) 22, angles[21], time);
            return ok && ok21 && ok22;
        }
        return ok;
    }

    /** 官方開機 START（cmd 0x01，無 payload）：狀態查詢＋電源初始化。官方
     *  ChestStartThread 在胸板串口連上後第一條發它（回覆 0x01 ACK 與 0x8A DC
     *  狀態；實機只見 0x8D 單 byte 週期過熱 telemetry。V352 反組譯顯示 START handler 旗標成立時
     *  亦可能發 3 byte 0x8D [01][hi][lo]，意義未知，所以唔好假設 0x8D 一定同 START 無關）。 */
    public boolean sendStart() {
        return port.send(RobotWire.CHEST_CMD_START, null);
    }

    /** 官方開機查「充電時播放」（cmd 0x35 [2]，官方 queryChargePlay() 原文）；
     *  MCU 側會順帶觸發 servo 掃描（模式 11）。 */
    public boolean queryChargePlay() {
        return port.send(RobotWire.CHEST_CMD_CHANGE_PLAY, new byte[]{2});
    }

    /** V352 firmware 聲納最小有效門檻（cm）：payload[1] 1..29 會被鉗到 30，只有 0 係關。 */
    public static final int SONAR_MIN_CM = 30;

    /** 聲納實際生效嘅門檻（cm）：<=0 → 0（關）；1..29 → 30（V352 下限）；上限 255（byte）。
     *  呼叫方用嚟同步狀態／UI，避免顯示值同 firmware 實際值唔一致。 */
    public static int effectiveSonarCm(int distanceCm) {
        if (distanceCm <= 0) return 0;
        return Math.max(SONAR_MIN_CM, Math.min(255, distanceCm));
    }

    /** 聲納配置：1.1.7.3 正確值為 subCmd=10, 距離 cm（byte 範圍）。
     *  V352 反組譯：payload[1] 1..29 會被 firmware 鉗到 30，所以呢度先鉗，送出值＝實際生效值。 */
    public boolean configureSonar(int distanceCm) {
        return port.send(RobotWire.CHEST_CMD_SETTING, new byte[]{10, (byte) effectiveSonarCm(distanceCm)});
    }

    /** PIR 使能：cmd=72，實測 1.1.7.3 固件有效 */
    public boolean setPirEnabled(boolean enabled) {
        return port.send((byte) 72, new byte[]{(byte) (enabled ? 1 : 0)});
    }

    /** 省電模式：cmd 0x40（RobotWire.CHEST_POWER_SAVE）。payload 跟原廠 1.1.7.3
     *  robotTakeARest()：2 byte，進入 [1,1]、離開 [0,0]（原廠兩 byte 永遠同值）。 */
    public boolean sendPowerSave(boolean on) {
        byte v = (byte) (on ? 1 : 0);
        return port.send(RobotWire.CHEST_POWER_SAVE, new byte[]{v, v});
    }

    /** 設定「充電時播放」：cmd 0x35 [1]／[0]（原廠 ALPHA_SET_CHARGE_PLAY；離開省電時
     *  若充電播放已開，原廠會先重發 [1] 再送 0x40 [0,0]）。 */
    public boolean setChargePlay(boolean open) {
        return port.send(RobotWire.CHEST_CMD_CHANGE_PLAY, new byte[]{(byte) (open ? 1 : 0)});
    }

    /** 直接送一條胸板命令（LAP 幀，SRC=05 DST=00；power_off 試驗用）。 */
    public boolean send(byte cmd, byte[] param) {
        return port.send(cmd, param);
    }

    /** 讀舵機角度 (cmd 13) - 回幀走 OnFrameListener 解析 */
    public boolean readServo(byte servoId) {
        if (servoId < 1 || servoId > 22) return false;
        if (!ServoEnableMask.isEnabled(servoId)) return false;
        return port.send(RobotWire.CHEST_CMD_READ_SERVO, new byte[]{servoId});
    }

    /**
     * 寫舵機 trim/偏差 (cmd 12, param [id][BE16 signed])。2026-09-06 官方 PC
     * tuner 實測還原：editor 約每分鐘自動全組寫一次，值≈3×(命令角度−home)；
     * 回覆 {@code 09 05 00 0c 00 <id>} = OK，{@code 01 <id>} = 該軸無回授。
     * 寫入掉電保持（官方寫入值橫跨多次重啟照讀回，見 2026-09-06 分析），即
     * chest EEPROM——亂寫會改出廠校準，調用方須經用戶明確寫入動作先好 call。
     */
    public boolean writeServoTrim(byte servoId, int trim) {
        if (servoId < 1 || servoId > 22) return false;
        if (!ServoEnableMask.isEnabled(servoId)) return false;
        if (trim < -32768) trim = -32768;
        if (trim > 32767) trim = 32767;
        byte[] p = new byte[]{servoId, (byte) ((trim >> 8) & 0xFF), (byte) (trim & 0xFF)};
        return port.send(RobotWire.CHEST_CMD_WRITE_TRIM, p);
    }

    /**
     * 修改舵機 ID (cmd 10, payload [舊id][新id]，胸板再經 servo 碼 205 轉發落 bus)。
     * 寫入舵機 EEPROM 掉電保持——調用方須經用戶明確寫入動作先好 call。
     * 注意：同一 bus 上不可以有兩個與 ID，改之前確保目標新 ID 無被佔用。
     */
    public boolean modifyServoId(byte oldId, byte newId) {
        if (oldId < 1 || oldId > 22) return false;
        if (newId < 1 || newId > 22) return false;
        if (!ServoEnableMask.isEnabled(oldId) || !ServoEnableMask.isEnabled(newId)) return false;
        return port.send(RobotWire.CHEST_CMD_MODIFY_SERVO_ID, new byte[]{oldId, newId});
    }

    /**
     * 讀舵機韌體版本 (cmd 14, payload [id])。胸板經 FC CF 頭轉發 servo 碼 1 落 bus，
     * 回覆經 OnFrameListener 以 cmd=14 幀送回，由 ChestQuery 認領／解析。
     * 純讀，不寫任何 EEPROM。
     */
    public boolean readMotorVersion(byte servoId) {
        if (servoId < 1 || servoId > 22) return false;
        if (!ServoEnableMask.isEnabled(servoId)) return false;
        return port.send(RobotWire.CHEST_CMD_READ_MOTOR_VERSION, new byte[]{servoId});
    }

    /**
     * 讀舵機硬件資訊 (cmd 33, payload [id]，servo 碼 18)。
     * 回覆經 OnFrameListener 以 cmd=33 幀送回，由 ChestQuery 認領／解析。
     * 純讀，不寫任何 EEPROM。
     */
    public boolean readMotorHardware(byte servoId) {
        if (servoId < 1 || servoId > 22) return false;
        if (!ServoEnableMask.isEnabled(servoId)) return false;
        return port.send(RobotWire.CHEST_CMD_READ_MOTOR_HARDWARE, new byte[]{servoId});
    }

    /**
     * 開始舵機韌體升級 (cmd 16, payload [id][len BE32])。payload 格式是推斷
     * （見 ServoUpgrade：胸板 cmd48 同款 [len BE32]＋全部舵機命令 id 行頭），
     * 官方 upgrade APK 無舵機升級實現，真機未驗證。
     * 注意：START 之後 chest／servo 可能已入升級態，調用方須整個流程跟到底。
     */
    public boolean startMotorUpdate(byte servoId, int fileLen) {
        if (servoId < 1 || servoId > 22) return false;
        if (!ServoEnableMask.isEnabled(servoId)) return false;
        if (fileLen <= 0) return false;
        byte[] p = new byte[5];
        p[0] = servoId;
        p[1] = (byte) ((fileLen >> 24) & 0xFF);
        p[2] = (byte) ((fileLen >> 16) & 0xFF);
        p[3] = (byte) ((fileLen >> 8) & 0xFF);
        p[4] = (byte) (fileLen & 0xFF);
        return port.send(RobotWire.CHEST_CMD_UPGRADE_MOTOR_START, p);
    }

    /**
     * 舵機韌體升級資料頁 (cmd 17, payload [id][0x01][seqHi][seqLo][64B])。
     * 64B 頁對應舵機 bootloader 的 64-byte flash 頁（112 頁＝7168B app 區，
     * 白牌 mega8 反彙編實證）；bank 1＝寫頁（2 保留，見 ServoUpgrade）。
     * data 不足 64B 時調用方先補零（doc 話補零至 68 byte）。
     */
    public boolean updateMotorPage(byte servoId, int seq, byte[] data64) {
        if (servoId < 1 || servoId > 22) return false;
        if (!ServoEnableMask.isEnabled(servoId)) return false;
        if (data64 == null || data64.length > 64 || seq < 0 || seq > 0xFFFF) return false;
        byte[] p = new byte[68];
        p[0] = servoId;
        p[1] = 0x01;
        p[2] = (byte) ((seq >> 8) & 0xFF);
        p[3] = (byte) (seq & 0xFF);
        System.arraycopy(data64, 0, p, 4, data64.length);
        return port.send(RobotWire.CHEST_CMD_UPGRADE_MOTOR_PAGE, p);
    }

    /** 讀胸板固件版本 cmd 51 */
    public boolean readVersion() {
        return port.send(RobotWire.CHEST_READ_VERSION, null);
    }

    /** 讀電池固件版本 (cmd 57 POWER_INFO，payload [3])。
     *  官方 Alpha2Services VersionCollector 同款（iz 命令：cmd 57 [3]）。 */
    public boolean readBatteryVersion() {
        return port.send(RobotWire.CHEST_POWER_INFO, new byte[]{3});
    }

    /** 讀機器人 SN/UUID (chest EEPROM, cmd 55 CHEST_READ_SID_EEPROM)。
     *  pure-direct 下取代經 alpha2services broadcast 查詢 (機身已無此 APK,
     *  robot.requestRobotUUID() 發出的 broadcast 永遠無人回覆, 見 misc/request_uuid)。
     *  payload [0x20]＝讀 32 byte（V352 firmware 將 payload[0] 當讀取長度並鉗 ≤0x20，
     *  原廠 base.3.002 同樣送 [0x20]；舊版無 payload 靠 checksum 位 >32 巧合鉗成 32）。回覆經 OnFrameListener
     *  以 cmd=55 (0x37) 幀送回, 由 MainActivity.queryChestRobotUuid() 等待/解析。 */
    public boolean readSidEeprom() {
        return port.send(RobotWire.CHEST_READ_SID_EEPROM, new byte[]{0x20});
    }

    /** 官方升級請求 ID（upgrade APK Alpha2SerialProtocol 請求一律 ID=1；
     *  05 是 LAP 頭，升級誤用會令 MCU 回 NAK——之前假 success 即這樣來）。 */
    public static final byte UPGRADE_ID = 1;

    /** 開始升級 chest：cmd 48 + 4B fileLen 大端（fileLen 必須 >0，負數編出來
     *  MCU 會當巨文件，有變磚風險，直接拒）。index 須 1..127（官方 getUnusedIndex
     *  從不用 0，ChestUpgrade 滾動分配）。 */
    public boolean startUpdate(int fileLen, int index) {
        if (fileLen <= 0) return false;
        byte[] p = new byte[4];
        p[0] = (byte) ((fileLen >> 24) & 0xFF);
        p[1] = (byte) ((fileLen >> 16) & 0xFF);
        p[2] = (byte) ((fileLen >> 8) & 0xFF);
        p[3] = (byte) (fileLen & 0xFF);
        return port.sendUpgrade(UPGRADE_ID, (byte) index, RobotWire.CHES_CMD_START_UPDATE, p);
    }

    public boolean updatePage(byte[] pageData, int pageLen, int index) {
        // pageLen 無檢查會 NegativeArraySize/OOM/arraycopy 越界，壞包直落 MCU。
        if (pageData == null || pageLen < 0 || pageLen > pageData.length) return false;
        if (pageLen == 0) return false;
        byte[] p = new byte[pageLen + 2];
        p[0] = (byte) ((pageLen >> 8) & 0xFF);
        p[1] = (byte) (pageLen & 0xFF);
        System.arraycopy(pageData, 0, p, 2, pageLen);
        return port.sendUpgrade(UPGRADE_ID, (byte) index, RobotWire.CHES_CMD_UPDATE_PAGE, p);
    }

    public boolean endUpdate(byte[] md5_16, int index) {
        if (md5_16 == null || md5_16.length != 16) return false;
        return port.sendUpgrade(UPGRADE_ID, (byte) index, RobotWire.CHES_CMD_UPDATE_END, md5_16);
    }

    /** 開始電池韌體升級 cmd 0x45：payload [fileLen BE32]（官方 BatteryModuleUpgradeTaskTask
     *  getCommandParam 同款）。index 須 1..127（官方 rolling index，見 BatteryUpgrade）。 */
    public boolean startBatteryUpdate(int fileLen, int index) {
        if (fileLen <= 0 || index < 1 || index > 127) return false;
        byte[] p = new byte[4];
        p[0] = (byte) ((fileLen >> 24) & 0xFF);
        p[1] = (byte) ((fileLen >> 16) & 0xFF);
        p[2] = (byte) ((fileLen >> 8) & 0xFF);
        p[3] = (byte) (fileLen & 0xFF);
        return port.sendUpgrade(UPGRADE_ID, (byte) index, RobotWire.CHEST_BATTERY_UPDATE_START, p);
    }

    /** 電池韌體升級資料頁 cmd 0x46：payload [pageLen BE16][≤128B data]（官方
     *  EmbeddedModelUpgradeTask.sendData 同款）。 */
    public boolean updateBatteryPage(byte[] pageData, int pageLen, int index) {
        if (pageData == null || pageLen <= 0 || pageLen > pageData.length || pageLen > 128
                || index < 1 || index > 127) return false;
        byte[] p = new byte[pageLen + 2];
        p[0] = (byte) ((pageLen >> 8) & 0xFF);
        p[1] = (byte) (pageLen & 0xFF);
        System.arraycopy(pageData, 0, p, 2, pageLen);
        return port.sendUpgrade(UPGRADE_ID, (byte) index, RobotWire.CHEST_BATTERY_UPDATE_PAGE, p);
    }

    /** 電池韌體升級完成 cmd 0x47：payload = 原始 16 byte MD5（官方 sendUpgradeEnd
     *  hexString2Bytes(mMd5) 同款，唔係 32 字元 ASCII）。 */
    public boolean endBatteryUpdate(byte[] md5_16, int index) {
        if (md5_16 == null || md5_16.length != 16 || index < 1 || index > 127) return false;
        return port.sendUpgrade(UPGRADE_ID, (byte) index, RobotWire.CHEST_BATTERY_UPDATE_END, md5_16);
    }

    /** 原始幀透傳（debug/serial/send、set_uuid、version fallback 用）。pure-direct 下取代 robot.chest_sendRawData。 */
    public boolean sendRaw(byte[] rawFrame) {
        if (rawFrame == null || rawFrame.length == 0) return false;
        // 低電量運動鎖：只擋運動幀（F8 8F LEN ID INDEX CMD；cmd = 3 / 5 / 52），LED／查詢照發。
        if (rawFrame.length > 5 && rawFrame[5] == (byte) 68 && MotionLock.isFull()) {
            return false; // 胸口 mute 燈（cmd 68）：極低電量鎖
        }
        if (rawFrame.length > 5 && MotionLock.refusesTx()) {
            byte cmd = rawFrame[5];
            if (cmd == RobotWire.CHEST_CMD_SENDMOTOR || cmd == RobotWire.CHES_CMD_MOTORANGLE
                    || cmd == RobotWire.CHEST_SET_ALL_ANGLE) {
                return false;
            }
        }
        return port.sendRaw(rawFrame);
    }
}
