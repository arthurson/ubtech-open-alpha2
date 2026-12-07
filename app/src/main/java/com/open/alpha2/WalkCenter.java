package com.open.alpha2;

import android.content.Context;
import android.util.Log;

import com.ubtechinc.alpha.hardware.HardwareDirectManager;
import com.ubtechinc.alpha.hardware.ubx.GaitProgram;
import com.ubtechinc.alpha.hardware.ubx.GaitWalker;
import com.ubtechinc.alpha.hardware.ubx.UbxPlayer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Map;

/**
 * 「按住向前行／向後行」：步態來自 assets/gait/walk_fwd.json、walk_back.json（由
 * scripts/ubx_to_gait.py 從 open-1508999860568-8step-smooth6.ubx 生成；後行＝前行步態
 * 時間反轉），引擎見 {@link GaitWalker}。
 *
 * <p>方向：{@link #hold(float)} ＝向前；{@link #hold(float, boolean)} 可選向後。正在行
 * 其中一個方向時要求相反方向，會先硬停（舵機保持末位姿）再由當前姿勢起步（起步第一格
 * 有限速，不會急扯）。</p>
 *
 * <p>語義：按住（{@link #hold}）＝起步後循環行；放手（{@link #release}）＝由當前姿勢
 * 線性收回站定姿勢然後停；{@code stopNow}＝硬停（舵機保持末位姿，與 ubx/stop 一致）。
 * 速度 1.0–2.0 倍（1.0 ＝ .ubx 原速），正在行時即時生效。步態送出間隔有 300ms 實機下限
 * （{@link GaitWalker#WALK_MIN_UPDATE_MS}，快過會不穩），所以 &gt;1.33x 會受下限保護、
 * 不會再加快。</p>
 *
 * <p>安全：網頁／腳本行路由租約守護——超過 {@link #LEASE_MS} 沒有續期（{@link #hold} 再叫）
 * 即自動放手，所以網頁死機／key-up 遺失／藍牙斷線不會一路行落去。本機直連手柄
 * key-up 可靠，用 {@link #holdLocal}（lease=0）避免心跳線程受阻時「行幾步就停」；
 * 藍牙斷線另有 GamepadCenter 的實體輸入 watchdog。普通動作播放經
 * {@code ubxPlayer.stop()} 搶佔，行路亦因此自動被截停。</p>
 */
public final class WalkCenter {
    private static final String TAG = "WalkCenter";
    public static final String ASSET = "gait/walk_fwd.json";
    public static final String ASSET_BACK = "gait/walk_back.json";
    /**
     * 租約：本機按鍵／面板每 ~120–250ms 續期，超過就當放手。
     * 700ms 太貼：手機／WebView 計時器或 HTTP 偶爾遲 >450ms，租約就過期 → 步態線程收步（舵機開始
     * 回 home）→ 遲到的續租再令它「截停重起」（由起步段重行）＝行了幾步忽然彈一下。1500ms 可容
     * 約 5 次續租遺失，頁面死機／斷網仍然約 1.5 秒（約 4 格）內收步。
     */
    public static final long LEASE_MS = 1500;
    public static final float DEFAULT_SPEED = 1.0f;
    /**
     * 放手後這段時間內，與方向的 hold（walk/start）當「放手前已經在途中的過期續租請求」，
     * 不重新起步。網頁每 250ms 送 walk/start、放手送 walk/stop，兩者走不同連線／線程，
     * walk/start 可以在 walk/stop 之後才到，會令已經收步的路被「截停再起」，
     * 變成放手之後還行多一輪租約（~1.5s）再收步。
     */
    public static final long STALE_START_MS = 350;

    private final Context appContext;
    private final UbxPlayer ubxPlayer;

    private volatile GaitProgram program;
    private volatile GaitProgram programBack;
    private volatile String loadError = "";
    private volatile String loadErrorBack = "";
    private volatile float baseSpeed = DEFAULT_SPEED;
    private volatile String lastError = "";
    private volatile long releasedAtMs;
    private volatile String releasedName = "";

    public WalkCenter(Context context, UbxPlayer ubxPlayer) {
        this.appContext = context.getApplicationContext();
        this.ubxPlayer = ubxPlayer;
    }

    // -- 步態載入 ------------------------------------------------------------

    private synchronized GaitProgram program() {
        if (program != null) return program;
        try {
            program = parse(new JSONObject(readAsset(ASSET)));
            loadError = "";
        } catch (Exception e) {
            loadError = String.valueOf(e.getMessage());
            Log.w(TAG, "gait load failed", e);
        }
        return program;
    }

    private synchronized GaitProgram programBack() {
        if (programBack != null) return programBack;
        try {
            programBack = parse(new JSONObject(readAsset(ASSET_BACK)));
            loadErrorBack = "";
        } catch (Exception e) {
            loadErrorBack = String.valueOf(e.getMessage());
            Log.w(TAG, "gait(back) load failed", e);
        }
        return programBack;
    }

    private String readAsset(String name) throws Exception {
        InputStream in = appContext.getAssets().open(name);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        } finally {
            try { in.close(); } catch (Exception ignore) { /* 忽略 */ }
        }
        return new String(bo.toByteArray(), "UTF-8");
    }

    private static GaitProgram parse(JSONObject o) throws Exception {
        JSONObject lead = o.getJSONObject("leadIn");
        JSONObject cyc = o.getJSONObject("cycle");
        JSONObject blend = o.getJSONObject("blend");
        JSONObject lim = o.getJSONObject("limits");
        int[][] lf = frames(lead.getJSONArray("frames"));
        int[][] cf = frames(cyc.getJSONArray("frames"));
        int[] home = pose(o.getJSONArray("home"));
        return new GaitProgram(lf, ints(lead.getJSONArray("ms")), cf, ints(cyc.getJSONArray("ms")),
                home, blend.getInt("msPerUnit"), blend.getInt("minMs"), blend.getInt("maxMs"),
                lim.getInt("entryMsPerUnit"), lim.getInt("minMsPerUnit"));
    }

    private static int[][] frames(JSONArray a) throws Exception {
        int[][] out = new int[a.length()][];
        for (int i = 0; i < out.length; i++) out[i] = pose(a.getJSONArray(i));
        return out;
    }

    /** 20 軸，逐軸 clamp 入校準範圍（防資料檔錯誤扯壞舵機）。 */
    private static int[] pose(JSONArray a) throws Exception {
        int[] p = new int[a.length()];
        for (int i = 0; i < p.length; i++) {
            p[i] = ApiValidator.clampServoAngle(i + 1, a.getInt(i));
        }
        return p;
    }

    private static int[] ints(JSONArray a) throws Exception {
        int[] p = new int[a.length()];
        for (int i = 0; i < p.length; i++) p[i] = a.getInt(i);
        return p;
    }

    // -- 控制 ----------------------------------------------------------------

    public String lastError() { return lastError; }

    public float baseSpeed() { return baseSpeed; }

    /** 預設（未受搖桿調節）速度，1.0–2.0。 */
    public void setBaseSpeed(float s) {
        baseSpeed = GaitWalker.clampSpeed(s);
    }

    /**
     * 按住（向前）：未行就起步，正在行就續租約＋更新速度。
     * @return true＝正在行（或已起步）；false＝起不到（lastError 有原因）
     */
    public boolean hold(float speed) {
        return hold(speed, false);
    }

    /**
     * 按住（本機手柄）：未行就起步，正在行與方向就更新速度＋續租約；正在行相反方向就
     * 先硬停再起步。本機 key-up 可靠，所以用 lease=0（不靠心跳；心跳線程受阻都不會
     * 行幾步就停），亦不受 {@link #STALE_START_MS} 的網頁續租去重影響（本機事件有序，
     * 放開再按同一方向要立即起回步）。
     *
     * @param back true＝向後行；false＝向前行
     * @return true＝正在行（或已起步）；false＝起不到（lastError 有原因）
     */
    public synchronized boolean holdLocal(float speed, boolean back) {
        return holdInternal(speed, back, 0L, true);
    }

    /**
     * 按住：未行就起步，正在行與方向就續租約＋更新速度；正在行相反方向就先硬停再起步。
     * @param back true＝向後行；false＝向前行
     * @return true＝正在行（或已起步）；false＝起不到（lastError 有原因）
     */
    public synchronized boolean hold(float speed, boolean back) {
        return holdInternal(speed, back, LEASE_MS, false);
    }

    private boolean holdInternal(float speed, boolean back, long leaseMs, boolean localHold) {
        if (!MainActivity.isBootServoReady()) {
            lastError = "booting";
            return false;
        }
        float sp = GaitWalker.clampSpeed(speed);
        String want = back ? UbxPlayer.WALK_BACK : UbxPlayer.WALK_FWD;
        // 放手後收步線程很快就完（放手即結束，舵機自己行回 home），所以這裡不可以
        // 靠 isWalking()：過期續租在線程完了之後才到，一樣要擋，否則會當新一次按下重新起步。
        // 本機手柄事件有序，沒有「舊 walk/start 遲到」問題，所以 localHold 不經這個閘。
        if (!localHold && want.equals(releasedName)
                && android.os.SystemClock.elapsedRealtime() - releasedAtMs < STALE_START_MS) {
            return true; // 放手前已送出的過期續租：忽略
        }
        if (ubxPlayer.isWalking() && !ubxPlayer.isWalkFinishing()) {
            if (want.equals(ubxPlayer.walkName())) {
                ubxPlayer.setWalkLeaseMs(leaseMs);
                ubxPlayer.setWalkSpeed(sp);
                ubxPlayer.beatWalk();
                return true;
            }
            // 相反方向：硬停（舵機保持末位姿），下面由當前指令姿勢重新起步。
            ubxPlayer.stop();
        }
        GaitProgram prog = back ? programBack() : program();
        if (prog == null) {
            lastError = "gait not loaded: " + (back ? loadErrorBack : loadError);
            return false;
        }
        // 普通動作播放中：搶佔（與 playActionDirect 一致）。
        if (ubxPlayer.isPlaying() && !ubxPlayer.isWalking()) ubxPlayer.stop();
        // 若正收步（已放手）：startWalk 內部會截停再起。
        boolean ok = ubxPlayer.startWalk(prog, HardwareDirectManager.get(appContext).chest(),
                sp, leaseMs, want);
        lastError = ok ? "" : ubxPlayer.lastError();
        return ok;
    }

    /** 有普通動作／其他播放正在行（不是行路）？連行 tick 見到就不搶回步。 */
    public boolean isOtherPlaying() {
        return ubxPlayer.isPlaying() && !ubxPlayer.isWalking();
    }

    /** 速度續更（正在行時才有效）。 */
    public void setSpeed(float s) {
        if (ubxPlayer.isWalking()) ubxPlayer.setWalkSpeed(GaitWalker.clampSpeed(s));
    }

    /** 租約續期。 */
    public void beat() {
        if (ubxPlayer.isWalking()) ubxPlayer.beatWalk();
    }

    /** 放手：收步回站定（線程自己完結）。 */
    public void release() {
        if (ubxPlayer.isWalking()) {
            if (!ubxPlayer.isWalkFinishing()) {
                releasedName = ubxPlayer.walkName();
                releasedAtMs = android.os.SystemClock.elapsedRealtime();
            }
            ubxPlayer.releaseWalk();
        }
    }

    /** 硬停：立即截停，舵機保持末位姿。 */
    public void stopNow() {
        if (ubxPlayer.isWalking()) ubxPlayer.stop();
    }

    public boolean isWalking() { return ubxPlayer.isWalking(); }

    /** 正在指定方向行（未放手）？back＝true 問向後，false 問向前。 */
    public boolean isWalking(boolean back) {
        return ubxPlayer.isWalking() && !ubxPlayer.isWalkFinishing()
                && (back ? UbxPlayer.WALK_BACK : UbxPlayer.WALK_FWD).equals(ubxPlayer.walkName());
    }

    // -- HTTP ----------------------------------------------------------------

    private static float speedParam(Map<String, String> q, String name, float def) {
        float v = ApiValidator.optionalFloat(q, name, def);
        if (Float.isNaN(v) || v < GaitWalker.MIN_SPEED || v > GaitWalker.MAX_SPEED) {
            throw new IllegalArgumentException("parameter '" + name + "' must be between "
                    + GaitWalker.MIN_SPEED + " and " + GaitWalker.MAX_SPEED + ", got: " + q.get(name));
        }
        return v;
    }

    /**
     * walk/start：起步或續租約（面板按住期間每 ~250ms 再叫一次，同時帶最新 speed）。
     * {@code dir=fwd|back}（預設 fwd）；正在行相反方向會先硬停再起步。
     */
    public HttpServer.ApiResponse startResponse(Map<String, String> query) {
        float sp = speedParam(query, "speed", baseSpeed);
        boolean back = "back".equals(
                ApiValidator.optionalEnum(query, "dir", new String[] {"fwd", "back"}, "fwd"));
        if (!MainActivity.isBootServoReady()) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"booting\"}");
        }
        if (!hold(sp, back)) {
            return HttpServer.ApiResponse.error("cannot start walk: " + lastError);
        }
        return statusResponse();
    }

    /** walk/stop：預設優雅收步；hard=true 立即硬停。 */
    public HttpServer.ApiResponse stopResponse(Map<String, String> query) {
        if (ApiValidator.optionalBoolean(query, "hard", false)) stopNow();
        else release();
        return statusResponse();
    }

    /** walk/speed：設預設速度（同時即時套用於正在行的路）。 */
    public HttpServer.ApiResponse speedResponse(Map<String, String> query) {
        float sp = speedParam(query, "value", baseSpeed);
        setBaseSpeed(sp);
        setSpeed(sp);
        return statusResponse();
    }

    public HttpServer.ApiResponse statusResponse() {
        return HttpServer.ApiResponse.ok("{\"ok\":true," + ubxPlayer.walkStatusJson()
                + ",\"defaultSpeed\":" + baseSpeed
                + ",\"leaseMs\":" + LEASE_MS
                + ",\"loaded\":" + (program != null)
                + ",\"loadedBack\":" + (programBack != null)
                + ",\"error\":\"" + JsonUtil.esc(lastError.isEmpty() ? loadError : lastError) + "\"}");
    }
}
