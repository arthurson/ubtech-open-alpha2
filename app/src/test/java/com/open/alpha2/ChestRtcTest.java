package com.open.alpha2;

import java.util.Arrays;
import java.util.TimeZone;

/**
 * ChestRtc 線格式／解析單元測試（零依賴，不用 JUnit）。
 * 實機 boot 讀取幀：RX f8 8f 0e 00 00 1d 1a 0c 1c 01 09 1d 14 a8 ed
 * → payload [1d 1a 0c 1c 01 09 1d 14] = 2026-12-28 09:29:20（GMT+8）。
 */
public final class ChestRtcTest {
    private static int passed = 0;
    private static int failed = 0;

    private ChestRtcTest() {}

    private static void check(boolean ok, String name) {
        if (ok) passed++; else { failed++; System.out.println("FAIL " + name); }
    }

    private static byte[] hex(String s) {
        String[] p = s.trim().split("\\s+");
        byte[] out = new byte[p.length];
        for (int i = 0; i < p.length; i++) out[i] = (byte) Integer.parseInt(p[i], 16);
        return out;
    }

    public static void main(String[] args) {
        check(Arrays.equals(hex("f8 8f 07 00 00 1d 24 ed"), ChestRtc.readFrame()),
                "readFrame");

        // logcat 2026-12-27 17:31:27 的 7-byte 時間（年 26 月 12 日 28 星期 1 09:31:27）
        byte[] time7 = hex("1a 0c 1c 01 09 1f 1b");
        byte[] expectedWrite = hex("f8 8f 0e 05 00 1c 1a 0c 1c 01 09 1f 1b b5 ed");
        check(Arrays.equals(expectedWrite, ChestRtc.writeFrame(time7)), "writeFrame bytes/checksum");

        boolean threw = false;
        try { ChestRtc.writeFrame(new byte[6]); } catch (IllegalArgumentException e) { threw = true; }
        check(threw, "writeFrame rejects 6 bytes");
        threw = false;
        try { ChestRtc.writeFrame(null); } catch (IllegalArgumentException e) { threw = true; }
        check(threw, "writeFrame rejects null");

        TimeZone tz = TimeZone.getTimeZone("GMT+08:00");
        byte[] reply8 = hex("1d 1a 0c 1c 01 09 1d 14");
        check(ChestRtc.parse(reply8, reply8.length, tz) == 1798421360000L,
                "parse 8-byte boot reply");
        byte[] reply9 = hex("1d 00 1a 0c 1c 01 09 1d 14");
        check(ChestRtc.parse(reply9, reply9.length, tz) == 1798421360000L,
                "parse 9-byte status=0 reply");
        byte[] badStatus = hex("1d 01 1a 0c 1c 01 09 1d 14");
        check(ChestRtc.parse(badStatus, badStatus.length, tz) == -1,
                "parse rejects status!=0");
        check(ChestRtc.parse(hex("1d 1a 0c 1c 01 09 1d"), 7, tz) == -1,
                "parse rejects too short");
        check(ChestRtc.parse(hex("1c 1a 0c 1c 01 09 1d 14"), 8, tz) == -1,
                "parse rejects wrong cmd");
        check(ChestRtc.parse(hex("1d 18 0c 1c 01 09 1d 14"), 8, tz) == -1,
                "parse rejects year < MIN_YEAR");

        System.out.println("ChestRtcTest: passed=" + passed + " failed=" + failed);
        System.exit(failed == 0 ? 0 : 1);
    }
}
