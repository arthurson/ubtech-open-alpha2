package android.content;

/** JVM 測試用最小 Context：只供 YouTubeMusicController 攞 SharedPreferences。 */
public class Context {
    public static final int MODE_PRIVATE = 0;
    public SharedPreferences prefs;
    public Context getApplicationContext() { return this; }
    public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
}
