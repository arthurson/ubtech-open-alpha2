package android.util;

/** JVM 測試用：android.jar 嘅 Log 每個方法都 throw "Stub!"。 */
public final class Log {
    private Log() {}
    public static int v(String t, String m) { return 0; }
    public static int d(String t, String m) { return 0; }
    public static int i(String t, String m) { return 0; }
    public static int w(String t, String m) { return 0; }
    public static int e(String t, String m) { return 0; }
    public static int w(String t, String m, Throwable e) { return 0; }
    public static int e(String t, String m, Throwable e) { return 0; }
    public static int d(String t, String m, Throwable e) { return 0; }
    public static int i(String t, String m, Throwable e) { return 0; }
}
