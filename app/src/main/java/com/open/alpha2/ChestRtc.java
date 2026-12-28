package com.open.alpha2;

import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.TimeZone;

/**
 * 胸板 RTC（cmd 0x1D 讀）。格式取自原廠 Alpha2Services v1.1.7.3：
 * 回覆 payload = [0x1D, 年-2000, 月, 日, 星期, 時, 分, 秒]，本地時間。
 * 純 Java，方便單元測試。
 */
public final class ChestRtc {
    public static final int CMD_WRITE = 0x1C;
    public static final int CMD_READ = 0x1D;
    /** 早過呢年當胸板 RTC 未校／掉電，唔可以寫入 Android。 */
    static final int MIN_YEAR = 2025;

    private ChestRtc() {}

    /** 查詢幀：f8 8f 07 00 00 1d 24 ed（sum = LEN + CMD）。 */
    public static byte[] readFrame() {
        return new byte[] {(byte) 0xF8, (byte) 0x8F, 7, 0, 0, CMD_READ, 7 + CMD_READ, (byte) 0xED};
    }

    /**
     * 寫入幀：f8 8f 0e 05 00 1c [年-2000 月 日 星期 時 分 秒] SUM ED。
     * LEN = 7 + 7 = 14；SUM = LEN + SRC + DST + CMD + Σpayload（官方 05 00 頭）。
     */
    public static byte[] writeFrame(byte[] time7) {
        if (time7 == null || time7.length != 7) {
            throw new IllegalArgumentException("time7 must be exactly 7 bytes");
        }
        int len = 14;
        int sum = len + 0x05 + 0x00 + CMD_WRITE;
        for (byte b : time7) sum += b & 0xFF;
        byte[] frame = new byte[len + 1];
        frame[0] = (byte) 0xF8;
        frame[1] = (byte) 0x8F;
        frame[2] = (byte) len;
        frame[3] = 0x05;
        frame[4] = 0x00;
        frame[5] = (byte) CMD_WRITE;
        System.arraycopy(time7, 0, frame, 6, 7);
        frame[13] = (byte) (sum & 0xFF);
        frame[14] = (byte) 0xED;
        return frame;
    }

    /** @return epoch ms；格式錯或時間不合理回 -1。容許 cmd 後多一個 0x00 status byte。 */
    public static long parse(byte[] p, int plen, TimeZone tz) {
        if (p == null || plen > p.length || (plen != 8 && plen != 9)) return -1;
        if (p[0] != CMD_READ || (plen == 9 && p[1] != 0)) return -1;
        int o = plen - 7;
        int year = 2000 + (p[o] & 0xFF);
        if (year < MIN_YEAR || year > 2099) return -1;
        Calendar c = new GregorianCalendar(tz);
        c.clear();
        c.setLenient(false);
        // p[o + 3] 係星期，唔 set：set 咗有機會令日期跳去另一日。
        c.set(year, (p[o + 1] & 0xFF) - 1, p[o + 2] & 0xFF,
                p[o + 4] & 0xFF, p[o + 5] & 0xFF, p[o + 6] & 0xFF);
        try {
            return c.getTimeInMillis();
        } catch (IllegalArgumentException e) {
            return -1;
        }
    }
}
