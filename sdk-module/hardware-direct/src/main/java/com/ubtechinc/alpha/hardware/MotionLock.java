package com.ubtechinc.alpha.hardware;

/**
 * 低電量運動鎖：鎖住之後，除了 {@code allowedId} 這個 .ubx 動作（低電量蹲下）之外，
 * 所有會動舵機的 TX（單舵機 / 全軸 / raw 運動幀）與新的播放、行路、policy task
 * 一律拒絕。LED / TTS / 音樂 / 查詢類幀不受影響。
 *
 * 判斷放在 {@link DirectChestController} 串口層，所以 HTTP API、MCP、gamepad、
 * 追蹤、fall recovery 等所有入口都自動被擋，不必逐個改。
 */
public final class MotionLock {
    private MotionLock() {}

    private static volatile boolean locked = false;
    /** 第二級（極低電量）：LED / TTS / 音頻 / 鏡頭 / mic 全停。 */
    private static volatile boolean full = false;
    /** 鎖 full 那條 worker 線程做「關燈」收尾時暫時繞過。 */
    private static final ThreadLocal<Boolean> bypassFull = new ThreadLocal<Boolean>();
    private static volatile String allowedId = "";
    /** 目前線程正在播的 ubx 名（UbxPlayer play 線程設置）；其他線程為 null。 */
    private static final ThreadLocal<String> playing = new ThreadLocal<String>();

    public static void lock(String allowedUbxId) {
        allowedId = allowedUbxId != null ? allowedUbxId : "";
        locked = true;
    }

    public static void unlock() {
        locked = false;
        allowedId = "";
    }

    public static boolean isLocked() {
        return locked;
    }

    public static void setFull(boolean on) {
        full = on;
    }

    /** 極低電量鎖（LED／音頻／TTS／鏡頭／mic）生效中？（bypass 線程除外） */
    public static boolean isFull() {
        return full && bypassFull.get() == null;
    }

    public static void enterFullBypass() {
        bypassFull.set(Boolean.TRUE);
    }

    public static void leaveFullBypass() {
        bypassFull.remove();
    }

    private static boolean isAllowedName(String name) {
        if (name == null) return false;
        String base = name.endsWith(".ubx") ? name.substring(0, name.length() - 4) : name;
        return base.equals(allowedId);
    }

    /** 新播放（UbxPlayer.play）是否要拒絕：鎖住且不是允許的動作。 */
    public static boolean refusesPlay(String name) {
        return locked && !isAllowedName(name);
    }

    /** UbxPlayer play 線程開始／結束時標記自己正在播哪個動作。 */
    public static void enterPlay(String name) {
        playing.set(name);
    }

    public static void leavePlay() {
        playing.remove();
    }

    /** 舵機 TX 是否要拒絕：鎖住，而且呼叫線程不是正在播允許動作的 play 線程。 */
    public static boolean refusesTx() {
        return locked && !isAllowedName(playing.get());
    }
}
