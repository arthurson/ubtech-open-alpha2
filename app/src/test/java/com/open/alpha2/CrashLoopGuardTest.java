package com.open.alpha2;

/** CrashLoopGuard + LowBattDebounce 單元測試（零依賴）。 */
public final class CrashLoopGuardTest {
    private static int passed = 0, failed = 0;
    private static void check(boolean ok, String name) { if (ok) passed++; else { failed++; System.out.println("FAIL " + name); } }

    public static void main(String[] args) {
        long t = 1_000_000;
        String csv = CrashLoopGuard.record("", t);
        check(CrashLoopGuard.restartAllowed(csv), "1st crash restarts");
        csv = CrashLoopGuard.record(csv, t + 2000);
        check(CrashLoopGuard.restartAllowed(csv), "2nd crash restarts");
        csv = CrashLoopGuard.record(csv, t + 4000);
        check(!CrashLoopGuard.restartAllowed(csv), "3rd crash within window stops restart");
        String later = CrashLoopGuard.record(csv, t + 4000 + CrashLoopGuard.WINDOW_MS + 1);
        check(CrashLoopGuard.restartAllowed(later), "after window old crashes age out");
        check(!later.contains(String.valueOf(t)), "aged entries dropped");
        check(CrashLoopGuard.restartAllowed(CrashLoopGuard.record("garbage,,x", t)), "garbage tolerated");
        check(CrashLoopGuard.restartAllowed(CrashLoopGuard.record("9999999999999,9999999999998", t)), "future timestamps (clock set back) ignored");
        check(CrashLoopGuard.restartAllowed(null) && CrashLoopGuard.record(null, t).equals(String.valueOf(t)), "null csv");

        LowBattDebounce d = new LowBattDebounce();
        check(!d.onReading(4, false, 5), "1st low reading does not power off");
        check(!d.onReading(3, false, 5), "2nd low reading does not power off");
        check(d.onReading(4, false, 5), "3rd consecutive confirms");
        check(d.onReading(2, false, 5), "stays confirmed");
        d.reset();
        d.onReading(1, false, 5); d.onReading(1, false, 5);
        check(!d.onReading(8, false, 5), "reading above threshold resets");
        check(!d.onReading(4, false, 5) && !d.onReading(4, false, 5), "streak restarted after reset");
        d.reset();
        d.onReading(1, false, 5); d.onReading(1, false, 5);
        check(!d.onReading(1, true, 5), "charging resets and never confirms");
        check(!d.onReading(1, false, 5), "streak restarted after charging");
        check(!new LowBattDebounce().onReading(-1, false, 5), "invalid pct ignored");
        System.out.println("CrashLoopGuardTest: passed=" + passed + " failed=" + failed);
        if (failed > 0) System.exit(1);
    }
}
