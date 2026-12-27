package com.ubtechinc.alpha.hardware;

/**
 * 2026-09: 由 sdk-module/ubtechalpha2robot 的 StaticValue 搬入（脫離
 * Alpha2OpenSdk 的一部分）。只收錄 pure-direct 下還有用的 wire 值，
 * 其他（全部為已不存在的 alpha2services binder/broadcast 設計的常數）
 * 隨舊 module 一起刪除。
 *
 * <p>每一個值都是與機身 MCU／系統 broadcast 的 wire contract，必須逐 byte
 * 一致，不可以改。
 */
public final class RobotWire {
    private RobotWire() {
    }

    // -- Broadcast action strings (第三方 app 接收用) --------------------------
    public static final String CHEST_ACTION = "com.ubtechinc.services.chest";
    public static final String SONAR_DISTANCE_ACTION = "com.ubtechinc.sonar.distance";
    public static final String SONAR_DISTANCE_EXTRA = "sonar_distance";
    public static final String ALPHA_BT_CONNECTION = "com.ubtechinc.services.bluetooth";
    public static final String ALPHA_QR_CODE = "com.ubt.alpha2.qr_code";
    public static final String ALPHA_WIFI_RESULT = "com.ubt.alpha2.wifiresult";

    // -- 胸板微控制器序列指令位元組 ---------------------------
    /** 官方開機 START（cmd 0x01）：狀態查詢＋電源初始化，回 0x8A(DC 狀態)。
     *  官方 Alpha2Services 開機 ChestStartThread 等串口連上後第一條就發它。 */
    public static final byte CHEST_CMD_START = 1;
    /** 官方關機 handshake 的胸板命令（cmd 0x02）。SDK 名 CHEST_CMD_STOP，
     *  但 firmware 實際當係「APP power off」：V142 會叫機械人坐低、放鬆舵機、
     *  切頭部電源再 log "APP Power off ok."。V352 反組譯：handler 讀 payload[0]，
     *  ==0 先回 ACK 並啟動關機流程，非 0 完全冇回覆。
     *  <p>原廠 1.1.7.3 serial service 對 len=0 的命令都會補一個 0x00
     *  （{@code f.b()}：LEN=8、cmd 後一個 0x00），所以線上 payload 係 [00]，唔係空。
     *  {@link com.open.alpha2.PowerControl} 關機時跟原廠送 [00]。
     *  1.1.7.3 AlphaMainSeviceImpl.processPowerOff() 喺 Android 斷電前送它。 */
    public static final byte CHEST_CMD_STOP = 2;
    public static final byte CHES_CMD_MOTORANGLE = 5;
    public static final byte CHEST_CMD_SETTING = 4;
    public static final byte CHES_CMD_START_UPDATE = 48;
    public static final byte CHES_CMD_UPDATE_PAGE = 49;
    public static final byte CHES_CMD_UPDATE_END = 50;
    /** 電池韌體升級開始 cmd 0x45（官方 upgrade.base.2.003 BatteryModuleUpgradeTaskTask；
     *  payload [檔案長度 4 byte 大端]，ACK status 0＝接受）。 */
    public static final byte CHEST_BATTERY_UPDATE_START = 0x45;
    /** 電池韌體升級資料頁 cmd 0x46（payload [長度 2 byte 大端, 資料 ≤128 byte]）。 */
    public static final byte CHEST_BATTERY_UPDATE_PAGE = 0x46;
    /** 電池韌體升級完成 cmd 0x47（payload = 原始 16 byte MD5）。 */
    public static final byte CHEST_BATTERY_UPDATE_END = 0x47;
    public static final byte CHEST_READ_VERSION = 51;
    /** 電池資訊/版本 cmd 57（V352 新命令 POWER_INFO；payload [3] 讀版本，
     *  官方 Alpha2Services VersionCollector 同款問法，回覆經 parseBatteryVersion
     *  解析——payload[1]==3 時版本字串由 payload[2] 起）。 */
    public static final byte CHEST_POWER_INFO = 57;
    /** 官方 v1.1.7.3 sendFreeAngle / robotStandup 用的全舵機命令
     *  （cmd 0x34 [20軸+BE16 time]）。5-mic 直驅舊實測 0x34 有 ACK 不動，
     *  故 5-mic 改行 cmd 3 同一 payload；2-mic 照官方用 cmd 52
     *  （見 DirectChestController.playAllServos）。 */
    public static final byte CHEST_SET_ALL_ANGLE = 52;
    /** 「充電時播放」設定/查詢（cmd 0x35）：官方開機 queryChargePlay() 發 [2] 查詢；
     *  MCU 側順帶觸發 servo 掃描（模式 11）。 */
    public static final byte CHEST_CMD_CHANGE_PLAY = 53;
    /** 讀舵機 trim/cmd13（DirectChestController.readServo）。 */
    public static final byte CHEST_CMD_READ_SERVO = 13;
    /** 寫舵機 trim/cmd12（DirectChestController.writeServoTrim，EEPROM 掉電保持）。 */
    public static final byte CHEST_CMD_WRITE_TRIM = 12;
    /** 群舵機播放幀：a.m 私有發送原文 cmd 3 [20軸byte + short time]（smali 實證，勿與 52 混用）。 */
    public static final byte CHEST_CMD_SENDMOTOR = 3;
    /** 修改舵機 ID/cmd10（DirectChestController.modifyServoId，payload [舊id][新id]，servo 碼 205）。 */
    public static final byte CHEST_CMD_MODIFY_SERVO_ID = 10;
    /** 讀舵機韌體版本/cmd14（DirectChestController.readMotorVersion，payload [id]，胸板經 FC CF 轉發 servo 碼 1）。 */
    public static final byte CHEST_CMD_READ_MOTOR_VERSION = 14;
    /** 讀舵機硬件資訊/cmd33（DirectChestController.readMotorHardware，payload [id]，servo 碼 18）。 */
    public static final byte CHEST_CMD_READ_MOTOR_HARDWARE = 33;
    /** 舵機韌體升級開始/cmd16（DirectChestController.startMotorUpdate，payload [id][len BE32]，推斷見 ServoUpgrade）。 */
    public static final byte CHEST_CMD_UPGRADE_MOTOR_START = 16;
    /** 舵機韌體升級資料頁/cmd17（DirectChestController.updateMotorPage，payload [id][0x01][seqHi][seqLo][64B]）。 */
    public static final byte CHEST_CMD_UPGRADE_MOTOR_PAGE = 17;
    /** 舵機韌體升級結果上行碼 134 [status][id]（status 0 = 成功）。 */
    public static final int CHEST_EVENT_MOTOR_UPGRADE = 134;
    public static final byte CHEST_READ_SID_EEPROM = 55;
    /** 省電模式 cmd 0x40：原廠 robotTakeARest() 發 2 byte，進入 [1,1]、離開 [0,0]。 */
    public static final byte CHEST_POWER_SAVE = 64;
    /** 胸板主動通知 Android「我要斷電」的上行 cmd 0x83（CHES_SEND_SHUTDWON）。
     *  原廠 processPowerOff(true)：停動作、播告別 TTS、延時送胸板 0x02＋頭板 0x16，
     *  最後反射 IPowerManager.shutdown(false,true)。 */
    public static final byte CHES_SEND_SHUTDOWN = (byte) 0x83;

    // -- 頭部微控制器序列指令位元組 ----------------------------
    /** 2-mic 耳燈（DeveloperEarLedData，9-byte payload）。5-mic 已失效。 */
    public static final byte LED_EAR = 1;
    /** 2-mic 眼燈（DeveloperEyesLedData，10-byte payload）。5-mic 已失效。 */
    public static final byte LED_EYE = 2;
    /** 2-mic 停燈：payload [1] = 耳燈，[0] = 眼燈（官方 stopEarLED/stopEyeLED）。 */
    public static final byte STOP_CMD = 8;
    /** 官方 HeadStartThread（只在 2-mic 行）：開機送 cmd 5（無 payload）。 */
    public static final byte HEAD_CMD_INIT_2MIC = 5;
    /** 官方 HeadStartThread（只在 2-mic 行）：cmd 0x20 payload [1]。 */
    public static final byte HEAD_CMD_READY_2MIC = 0x20;
    public static final byte HEAD_CONTROL_BYPASS = 39;
    public static final byte HEADER_READ_VERSION = 51;
    /** 頭部關機 cmd 0x16：官方 processPowerOff() 送完胸板 0x02 後即刻送它；
     *  原廠 len=0 會補一個 0x00，線上 payload 係 [00]。 */
    public static final byte HEAD_SHUTDOWN = 22;
    /** 語音狀態耳燈 cmd 0x0A（2-mic；原廠 Alpha2SpeechStateIndication.startEarLED）。 */
    public static final byte HEAD_CMD_EAR_LED = 10;
    /** 語音狀態眼燈 cmd 0x0B（2-mic）；原廠 stopEyeLED 發 [0,0]，進／離省電、關機前先行。 */
    public static final byte HEAD_CMD_EYE_LED = 11;
    /** 頭部重開機 cmd 0x21（HEADER_SYSTEM_REBOOT）。原廠 msgID 48 handler 送
     *  header cmd 33、len=0，經 serial service 組幀後線上 payload 係 [00]。 */
    public static final byte HEADER_SYSTEM_REBOOT = 33;
}
