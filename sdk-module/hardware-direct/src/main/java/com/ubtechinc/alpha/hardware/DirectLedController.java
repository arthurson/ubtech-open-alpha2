package com.ubtechinc.alpha.hardware;

import android.util.Log;

/**
 * 頭/眼/嘴 LED 直驅，按 {@code ro.hardware.version} 分兩條後端：
 *
 * <ul>
 *   <li><b>5-mic (alpha2_10005)</b>：JNI 直驅 libhead_led.so（/dev/led_eye，
 *       ioctl 號與 1.1.7.3 相同：On=0x4c00/OFF=0x4c01/Eye=0x4c02/Head=0x4c03/
 *       Mouth=0x4c04，反匯編核對過），即原路徑不變。</li>
 *   <li><b>2-mic (alpha2_10002)</b>：沒有 mouth LED；耳/眼 LED 經頭板 MCU
 *       串口 cmd 0x01/0x02/0x08（官方 Alpha2RobotApi 同款 payload），
 *       見 {@link DirectHeadController#setEarLed2Mic}。</li>
 * </ul>
 *
 * <p>為避免 sdk-module 硬件層與 app 層的循環依賴，5-mic 用反射調用
 * {@code com.ubtechinc.alpha.jni.LedControl}（3.002 原裝包名；舊
 * {@code com.ubtechinc.mic5.LedControl} 保留文件但不再引用）。
 * 這樣 hardware-direct 編譯期不依賴 app，執行時通過自身 dex 找到類。</p>
 */
public final class DirectLedController {
    private static final String TAG = "DirectLedController";
    private static final String LED_CTRL = "com.ubtechinc.alpha.jni.LedControl";

    private DirectLedController() {}

    // 複用 AIDL_REFERENCE 3.1 的已驗證參數表
    // p1 color 1紅2綠3藍4黄5紫6青7白, p2 亮度1-9, p5/p6 時序, p7 runTime, p8 mode
    // p3/p4 用全 mask（31/31，跟上面講的原 binder 行為；之前誤傳 color，
    // 搞到同一隻色比 LedCenter preset 暗一截）。
    public static boolean setHead5Mic(int color, int bright, int p5, int p6, int runTime, int mode) {
        if (MotionLock.isFull()) return false; // 極低電量鎖
        if (HardwareVersion.is2Mic()) {
            // 2-mic 耳燈沒有 color/mode：官方 2-mic 分支只傳 bright + up/down/run。
            return setHead2Mic(color, bright, 31, 31, p5, p6, runTime);
        }
        boolean ok = callLedReflect("ledSetHead",
                new Object[]{color, bright, 31, 31, p5, p6, runTime, mode}, "head color=" + color + " mode=" + mode);
        if (ok) recordHead(color, bright, 31, 31);
        return ok;
    }

    public static boolean setMouth(int runTime, int breathe, int off, int play, int mode) {
        if (MotionLock.isFull()) return false; // 極低電量鎖
        if (HardwareVersion.is2Mic()) {
            // 2-mic 沒有嘴燈（官方 PlayMouthLedBlockData / XMPP mouth LED 都是 no-op）。
            return true;
        }
        boolean ok = callLedReflect("ledSetMouth",
                new Object[]{runTime, breathe, off, play, mode},
                "mouth mode=" + mode + " breathe=" + breathe + "ms off=" + off + "ms");
        if (ok) recordMouth(runTime, breathe, off, play, mode);
        return ok;
    }

    public static boolean setOff() {
        if (MotionLock.isFull()) return false; // 極低電量鎖
        if (HardwareVersion.is2Mic()) {
            return setOff2Mic();
        }
        // 3.002 簽名 ledSetOFF(I)：反匯編證實該 int 只進 log（mov r3,r4 → __android_log_print），不落硬件，傳 0。
        // 注意：這個 ioctl 號本身會連 wifi 12/13 一起清——硬件上頭+眼是一起關，
        // 所以成功的時候兩邊 mirror 一起記 off。嘴通道一樣會死，立即補回（之前呼正在吸時才補）。
        boolean ok = callLedReflect("ledSetOFF", new Object[]{0}, "ledSetOFF");
        if (ok) {
            recordHeadOff();
            recordEyeOff();
            restoreMouthAfterOff();
        }
        return ok;
    }

    // 反射快取：之前每次打燈都 Class.forName + getMethod 全套（disco 高頻下
    // 每秒十幾次，又跑在 Visualizer callback thread）。現在 resolve 一次留用。
    private static final Object INIT_LOCK = new Object();
    private static volatile boolean sInitDone = false;
    private static volatile boolean sInitOk = false;
    private static Class<?> sCls = null;
    private static java.lang.reflect.Method sOpen = null;
    private static java.lang.reflect.Method sClose = null;
    private static java.lang.reflect.Method sHead = null;
    private static java.lang.reflect.Method sEye = null;
    private static java.lang.reflect.Method sMouth = null;
    private static java.lang.reflect.Method sOn = null;
    private static java.lang.reflect.Method sOff = null;

    private static boolean ensureInit() {
        if (sInitDone) return sInitOk;
        synchronized (INIT_LOCK) {
            if (sInitDone) return sInitOk;
            boolean ok = false;
            try {
                sCls = Class.forName(LED_CTRL);
                sOpen = sCls.getMethod("open");
                try {
                    sClose = sCls.getMethod("close");
                } catch (NoSuchMethodException e) {
                    // close 不存在＝下面直接拒絕，不要每次 open 漏一個 fd——
                    // 高頻打燈會拖死整部機，大聲 log 出來等 logcat 看到。
                    Log.e(TAG, "LedControl.close() NOT FOUND - refusing LED calls to avoid leaking an fd per open()");
                    sClose = null;
                }
                Class<?>[] i8 = new Class[]{int.class, int.class, int.class, int.class,
                        int.class, int.class, int.class, int.class};
                Class<?>[] i5 = new Class[]{int.class, int.class, int.class, int.class, int.class};
                Class<?>[] i1 = new Class[]{int.class};
                sHead = sCls.getMethod("ledSetHead", i8);
                sEye = sCls.getMethod("ledSetEye", i8);
                sMouth = sCls.getMethod("ledSetMouth", i5);
                sOn = sCls.getMethod("ledSetOn", i1);
                sOff = sCls.getMethod("ledSetOFF", i1);
                // 核心三件齊＋close 在才算得；mouth/on/off 缺不致命
                // （對應功能單獨回 false），不要拖累頭/眼。
                ok = sOpen != null && sHead != null && sEye != null && sClose != null;
            } catch (Throwable t) {
                Log.w(TAG, "LED reflect init failed: " + t.getMessage());
            }
            // 衰了不 latch——遲載入的 .so 下次再試（之前 latch 死要等 reboot）。
            sInitOk = ok;
            sInitDone = ok;
            return ok;
        }
    }

    private static java.lang.reflect.Method methodFor(String method) {
        if ("ledSetHead".equals(method)) return sHead;
        if ("ledSetEye".equals(method)) return sEye;
        if ("ledSetMouth".equals(method)) return sMouth;
        if ("ledSetOn".equals(method)) return sOn;
        if ("ledSetOFF".equals(method)) return sOff;
        return null;
    }

    // 全局驅動鎖：disco 線程／pad 燈線程／HTTP 線程／wifi 燈／嘴燈全部經這裡打
    // /dev/led_eye，舊驅動疑似頂不順併發 open（幾次硬 hang 無 ANR、adb 齊死
    // 都是 disco 高頻期）。一起排隊，一次一個，慢幾 ms 好過死機。
    // 注意：任何直接碰 LedControl（open→ioctl→close）的路都要經這個鎖，
    // 不可以自己另起爐灶，否則與正在排隊的打燈撞 open 即有機會 wedge 成部機。
    private static final Object DRIVER_LOCK = new Object();

    /** 把一段直接碰 LedControl（open→ioctl→close）的 code 包入全局驅動鎖，
     *  與所有經 callLedReflect 的打燈排同一條隊。鎖只是包 ioctl 本身，
     *  重試 sleep 留在外面，不要塞住其他燈。r 掟出來的 Throwable 照 propagate。 */
    public static void runExclusive(Runnable r) {
        synchronized (DRIVER_LOCK) {
            r.run();
        }
    }

    private static boolean callLedReflect(String method, Object[] args, String desc) {
        if (MotionLock.isFull()) return false; // 極低電量鎖
        synchronized (DRIVER_LOCK) {
            return callLedReflectLocked(method, args, desc);
        }
    }

    // -- 批量 ioctl ---------------------------------------------------------
    // 一次 open → N 個 ioctl → 一次 close（同一個 DRIVER_LOCK 內）。
    // 省 fd 開關＋反射，成組燈一次性換，中間無黑場——pad 獨立關（OFF＋補燈）、
    // disco 每轉多燈齊推用，後者還順手減輕驅動負載。全部成功先回 true；
    // 衰一步即停（後面不做，不 hammer wedged 中的驅動），回 false。
    // state mirror 照逐個記（最後一個贏，與逐個打一致）。
    public static final class LedOp {
        final String method;
        final Object[] args;
        final String desc;
        private LedOp(String method, Object[] args, String desc) {
            this.method = method;
            this.args = args;
            this.desc = desc;
        }
        public static LedOp off() {
            return new LedOp("ledSetOFF", new Object[]{0}, "ledSetOFF");
        }
        public static LedOp head(int p1, int p2, int p3, int p4, int p5, int p6, int p7, int p8) {
            return new LedOp("ledSetHead",
                    new Object[]{p1, p2, p3, p4, p5, p6, p7, p8}, "head raw p1=" + p1 + " p8=" + p8);
        }
        public static LedOp eye(int p1, int p2, int p3, int p4, int p5, int p6, int p7, int p8) {
            return new LedOp("ledSetEye",
                    new Object[]{p1, p2, p3, p4, p5, p6, p7, p8}, "eye raw p1=" + p1 + " p8=" + p8);
        }
        public static LedOp mouth(int runTime, int breathe, int off, int play, int mode) {
            return new LedOp("ledSetMouth",
                    new Object[]{runTime, breathe, off, play, mode},
                    "mouth mode=" + mode + " breathe=" + breathe + "ms");
        }
        public static LedOp on(int index) {
            return new LedOp("ledSetOn", new Object[]{index}, "ledSetOn " + index);
        }
    }

    public static boolean runBatch(java.util.List<LedOp> ops) {
        if (MotionLock.isFull()) return false; // 極低電量鎖
        synchronized (DRIVER_LOCK) {
            if (HardwareVersion.is2Mic()) {
                return runBatch2Mic(ops);
            }
            try {
                if (!ensureInit()) return false;
                Object openRes = sOpen.invoke(null);
                if (openRes instanceof Boolean && !(Boolean) openRes) {
                    Log.w(TAG, "LedControl.open() failed for batch x" + ops.size());
                    return false;
                }
                boolean allOk = true;
                try {
                    for (int oi = 0; oi < ops.size(); oi++) {
                        LedOp op = ops.get(oi);
                        java.lang.reflect.Method m = methodFor(op.method);
                        if (m == null) {
                            Log.w(TAG, "LED method not found: " + op.method);
                            allOk = false;
                            break;
                        }
                        Object r = m.invoke(null, op.args);
                        boolean raw = r instanceof Boolean ? (Boolean) r : false;
                        // 與 callLedReflectLocked 一樣：返回值是反的（成功＝0/false）。
                        boolean ok = !raw;
                        Log.d(TAG, (ok ? "LED OK: " : "LED FAIL: ") + op.desc + " raw=" + raw);
                        if (!ok) {
                            allOk = false;
                            break;
                        }
                        recordOp(op);
                        // OFF 會連嘴通道一起清——立即同一個 open 裡面補回
                        // （之前呼正在吸時才補；後面有顯式 mouth op 的時候不必，它會覆寫）。
                        // 不補的話個嘴永久黑（disco 變先推、TTS 一次性，不會自己回來）。
                        if ("ledSetOFF".equals(op.method) && !hasMouthOpLater(ops, oi)) {
                            restoreMouthLocked();
                        }
                    }
                } finally {
                    if (sClose != null) {
                        try { sClose.invoke(null); } catch (Exception ignore) {}
                    }
                }
                return allOk;
            } catch (Throwable t) {
                Log.w(TAG, "LED batch exception: " + t.getMessage());
                return false;
            }
        }
    }

    /** batch 裡面 OFF 後面還有沒有顯式 mouth op（有就不必自動補）。 */
    private static boolean hasMouthOpLater(java.util.List<LedOp> ops, int idx) {
        for (int i = idx + 1; i < ops.size(); i++) {
            if ("ledSetMouth".equals(ops.get(i).method)) return true;
        }
        return false;
    }

    /** 同一個 open 裡面補回個嘴（之前呼正在吸時才做；record 不動）。
     *  外面（burst／setOff）那些自己 open／close，行下面個 public 版。 */
    private static void restoreMouthLocked() {
        if (sMouth == null || sMouthMode != 1) return;
        try {
            Object r = sMouth.invoke(null,
                    new Object[]{sMouthRun, sMouthBreathe, sMouthOffDur, sMouthPlay, sMouthMode});
            boolean raw = r instanceof Boolean ? (Boolean) r : false;
            Log.d(TAG, (!raw ? "LED OK: " : "LED FAIL: ") + "mouth restore mode=1 raw=" + raw);
        } catch (Throwable t) {
            Log.w(TAG, "LED mouth restore exception: " + t.getMessage());
        }
    }

    /** 外面用：全局 OFF 之後補回個嘴（之前呼正在吸時才做）。自己開關一次。 */
    public static boolean restoreMouthAfterOff() {
        if (MotionLock.isFull()) return false; // 極低電量鎖
        if (HardwareVersion.is2Mic()) return true; // 2-mic 沒有嘴燈
        synchronized (DRIVER_LOCK) {
            try {
                if (!ensureInit()) return false;
                Object openRes = sOpen.invoke(null);
                if (openRes instanceof Boolean && !(Boolean) openRes) return false;
                try {
                    restoreMouthLocked();
                    return true;
                } finally {
                    if (sClose != null) {
                        try { sClose.invoke(null); } catch (Exception ignore) {}
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "LED mouth restore exception: " + t.getMessage());
                return false;
            }
        }
    }

    /** batch 成功的時候逐個記 mirror（與逐個打一致；OFF 清頭+眼，不碰嘴 record）。 */
    private static void recordOp(LedOp op) {
        if ("ledSetOFF".equals(op.method)) {
            recordHeadOff();
            recordEyeOff();
        } else if ("ledSetHead".equals(op.method)) {
            recordHead((Integer) op.args[0], (Integer) op.args[1],
                    (Integer) op.args[2], (Integer) op.args[3]);
        } else if ("ledSetEye".equals(op.method)) {
            recordEye((Integer) op.args[0], (Integer) op.args[1],
                    (Integer) op.args[2], (Integer) op.args[3]);
        } else if ("ledSetMouth".equals(op.method)) {
            recordMouth((Integer) op.args[0], (Integer) op.args[1], (Integer) op.args[2],
                    (Integer) op.args[3], (Integer) op.args[4]);
        }
    }

    private static boolean callLedReflectLocked(String method, Object[] args, String desc) {
        if (MotionLock.isFull()) return false; // 極低電量鎖
        try {
            if (!ensureInit()) return false;
            java.lang.reflect.Method m = methodFor(method);
            if (m == null) {
                Log.w(TAG, "LED method not found: " + method);
                return false;
            }
            Object openRes = sOpen.invoke(null);
            if (openRes instanceof Boolean && !(Boolean) openRes) {
                Log.w(TAG, "LedControl.open() failed for " + desc);
                return false;
            }
            boolean raw = false;
            try {
                Object r = m.invoke(null, args);
                raw = r instanceof Boolean ? (Boolean) r : false;
            } finally {
                if (sClose != null) {
                    try { sClose.invoke(null); } catch (Exception ignore) {}
                }
            }
            // libhead_led.so 的返回值是反的：ioctl 成功返回 0(false)，失敗返回 0xF2(true)，見 MouthLedData:100
            boolean ok = !raw;
            Log.d(TAG, (ok ? "LED OK: " : "LED FAIL: ") + desc + " raw=" + raw);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "LED exception " + desc + ": " + t.getMessage());
            return false;
        }
    }

    /**
     * 全參數直驅（p1..p8 原樣透傳）。MainActivity 原來經 binder 調
     * header_ledSetHead5Mic(color, brightness, 31, 31, p5, p6, MAX, p8) /
     * header_ledSetEye5Mic(color, brightness, 255, 255, p5, p6, MAX, p8)，
     * pure-direct 下 p3/p4 保持原值，行為不變。
     */
    public static boolean setHead5MicRaw(int p1, int p2, int p3, int p4, int p5, int p6, int p7, int p8) {
        if (MotionLock.isFull()) return false; // 極低電量鎖
        if (HardwareVersion.is2Mic()) {
            return setHead2Mic(p1, p2, p3, p4, p5, p6, p7);
        }
        boolean ok = callLedReflect("ledSetHead",
                new Object[]{p1, p2, p3, p4, p5, p6, p7, p8}, "head raw p1=" + p1 + " p8=" + p8);
        if (ok) recordHead(p1, p2, p3, p4);
        return ok;
    }

    public static boolean setEye5MicRaw(int p1, int p2, int p3, int p4, int p5, int p6, int p7, int p8) {
        if (MotionLock.isFull()) return false; // 極低電量鎖
        if (HardwareVersion.is2Mic()) {
            return setEye2Mic(p1, p2, p3, p4, p5, p6, p7);
        }
        boolean ok = callLedReflect("ledSetEye",
                new Object[]{p1, p2, p3, p4, p5, p6, p7, p8}, "eye raw p1=" + p1 + " p8=" + p8);
        if (ok) recordEye(p1, p2, p3, p4);
        return ok;
    }

    // 預設：與 MainActivity 的 translateColor 等價
    public static boolean headSolid(int color) {
        if (MotionLock.isFull()) return false; // 極低電量鎖
        return setHead5Mic(color, 9, Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 0);
    }
    public static boolean clear() { return setOff(); }

    /**
     * pure-direct 下取代 AIDL stop5MicEarLED / stop5MicEyeLED。
     * 獨立停：空 mask（p3/p4=0）寫回同一個 zone——只關自己，
     * 眼／頭／wifi／pad 互不影響。以前行 ledSetOFF（一鑊清空），
     * 現在要整組關先用 clear()/setOff()。
     */
    public static boolean stopHead5Mic() {
        if (MotionLock.isFull()) return false; // 極低電量鎖
        if (HardwareVersion.is2Mic()) {
            return stopHead2Mic();
        }
        boolean ok = setHead5MicRaw(7, 9, 0, 0, Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 0);
        if (ok) recordHeadOff();
        return ok;
    }
    public static boolean stopEye5Mic() {
        if (MotionLock.isFull()) return false; // 極低電量鎖
        if (HardwareVersion.is2Mic()) {
            return stopEye2Mic();
        }
        boolean ok = setEye5MicRaw(7, 9, 0, 0, Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 0);
        if (ok) recordEyeOff();
        return ok;
    }

    // -- 最後燈態 mirror --------------------------------------------------
    // 硬件 write-only，讀不回——這裡記下經這個 class 打出去的最後一轉參數，
    // 給 /api/led/state/get 回前端畫 mirror（逐粒按試燈用）。只是成功的時候記；
    // -1＝開機以來未打過。注意：debugJniLed 直透 raw 不經這裡，那段時間
    // mirror 會滯後（它收尾多數會送回個 stop，那下就會同步回）。
    private static volatile int sHeadP1 = -1;
    private static volatile int sHeadP2 = -1;
    private static volatile int sHeadP3 = -1;
    private static volatile int sHeadP4 = -1;
    private static volatile int sEyeP1 = -1;
    private static volatile int sEyeP2 = -1;
    private static volatile int sEyeP3 = -1;
    private static volatile int sEyeP4 = -1;
    private static volatile int sMouthRun = -1;
    private static volatile int sMouthBreathe = -1;
    private static volatile int sMouthOffDur = -1;
    private static volatile int sMouthPlay = -1;
    private static volatile int sMouthMode = -1;

    private static void recordHead(int p1, int p2, int p3, int p4) {
        sHeadP1 = p1; sHeadP2 = p2; sHeadP3 = p3; sHeadP4 = p4;
    }
    private static void recordEye(int p1, int p2, int p3, int p4) {
        sEyeP1 = p1; sEyeP2 = p2; sEyeP3 = p3; sEyeP4 = p4;
    }
    private static void recordMouth(int runTime, int breathe, int off, int play, int mode) {
        sMouthRun = runTime; sMouthBreathe = breathe; sMouthOffDur = off;
        sMouthPlay = play; sMouthMode = mode;
    }
    private static void recordHeadOff() {
        sHeadP1 = 0; sHeadP2 = 0; sHeadP3 = 0; sHeadP4 = 0;
    }
    private static void recordEyeOff() {
        sEyeP1 = 0; sEyeP2 = 0; sEyeP3 = 0; sEyeP4 = 0;
    }

    // -- 2-mic 串口後端 (alpha2_10002) ------------------------------------
    // 跟 1.1.7.3 官方 Alpha2RobotApi 的 2-mic 分支：
    //   耳燈 cmd 0x01, 眼燈 cmd 0x02, 停耳 [1] / 停眼 [0] 都是 cmd 0x08。
    // 2-mic 沒有嘴燈、沒有 pad/wifi 燈（ledSetOn 無效），這兩類一律 no-op。

    private static DirectHeadController head2Mic() {
        HardwareDirectManager m = HardwareDirectManager.peek();
        return m == null ? null : m.head();
    }

    private static boolean setHead2Mic(int color, int bright, int p3, int p4,
                                       int upMs, int downMs, int runMs) {
        DirectHeadController h = head2Mic();
        if (h == null) {
            Log.w(TAG, "2mic head serial not ready (head)");
            return false;
        }
        boolean ok = h.setEarLed2Mic(bright, upMs, downMs, runMs);
        if (ok) recordHead(color, bright, p3, p4);
        return ok;
    }

    private static boolean setEye2Mic(int color, int bright, int p3, int p4,
                                      int upMs, int downMs, int runMs) {
        DirectHeadController h = head2Mic();
        if (h == null) {
            Log.w(TAG, "2mic head serial not ready (eye)");
            return false;
        }
        boolean ok = h.setEyeLed2Mic(color, bright, upMs, downMs, runMs);
        if (ok) recordEye(color, bright, p3, p4);
        return ok;
    }

    private static boolean stopHead2Mic() {
        DirectHeadController h = head2Mic();
        if (h == null) return false;
        boolean ok = h.stopEarLed2Mic();
        if (ok) recordHeadOff();
        return ok;
    }

    private static boolean stopEye2Mic() {
        DirectHeadController h = head2Mic();
        if (h == null) return false;
        boolean ok = h.stopEyeLed2Mic();
        if (ok) recordEyeOff();
        return ok;
    }

    private static boolean setOff2Mic() {
        DirectHeadController h = head2Mic();
        if (h == null) return false;
        boolean a = h.stopEarLed2Mic();
        boolean b = h.stopEyeLed2Mic();
        if (a && b) {
            recordHeadOff();
            recordEyeOff();
        }
        return a && b;
    }

    private static boolean runBatch2Mic(java.util.List<LedOp> ops) {
        boolean allOk = true;
        for (int i = 0; i < ops.size(); i++) {
            LedOp op = ops.get(i);
            boolean ok;
            if ("ledSetOFF".equals(op.method)) {
                ok = setOff2Mic();
            } else if ("ledSetHead".equals(op.method)) {
                ok = setHead2Mic((Integer) op.args[0], (Integer) op.args[1],
                        (Integer) op.args[2], (Integer) op.args[3],
                        (Integer) op.args[4], (Integer) op.args[5], (Integer) op.args[6]);
            } else if ("ledSetEye".equals(op.method)) {
                ok = setEye2Mic((Integer) op.args[0], (Integer) op.args[1],
                        (Integer) op.args[2], (Integer) op.args[3],
                        (Integer) op.args[4], (Integer) op.args[5], (Integer) op.args[6]);
            } else {
                // 2-mic 沒有嘴燈／pad／wifi 燈：照成功算，不要拖累整個 batch。
                ok = true;
            }
            if (!ok) {
                Log.w(TAG, "2mic LED op failed: " + op.desc);
                allOk = false;
                break;
            }
        }
        return allOk;
    }

    /** 最後頭/眼參數（p1-p4）——ledPadSet 獨立關之後補燈用。
     *  未打過（-1）／關了（0）回 null，不要補。 */
    public static int[] lastHeadParams() {
        if (sHeadP1 <= 0) return null;
        return new int[]{sHeadP1, sHeadP2, sHeadP3, sHeadP4};
    }
    public static int[] lastEyeParams() {
        if (sEyeP1 <= 0) return null;
        return new int[]{sEyeP1, sEyeP2, sEyeP3, sEyeP4};
    }
    /** 最後燈態 JSON（全部 int，無需 escape）：未打過＝-1，關了＝0。 */
    public static String lastStateJson() {
        return "{\"ok\":true,\"head\":{\"color\":" + sHeadP1
                + ",\"brightness\":" + sHeadP2
                + ",\"p3\":" + sHeadP3 + ",\"p4\":" + sHeadP4 + "}"
                + ",\"eye\":{\"color\":" + sEyeP1
                + ",\"brightness\":" + sEyeP2
                + ",\"p3\":" + sEyeP3 + ",\"p4\":" + sEyeP4 + "}"
                + ",\"mouth\":{\"runTime\":" + sMouthRun
                + ",\"breatheMs\":" + sMouthBreathe
                + ",\"offMs\":" + sMouthOffDur
                + ",\"playMs\":" + sMouthPlay
                + ",\"mode\":" + sMouthMode + "}}";
    }
}
