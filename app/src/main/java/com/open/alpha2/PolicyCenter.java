package com.open.alpha2;

import android.content.Context;
import android.util.Log;

import com.ubtechinc.alpha.hardware.HardwareDirectManager;
import com.ubtechinc.alpha.hardware.DirectChestController;
import com.ubtechinc.alpha.hardware.policy.Alpha2PolicyIo;
import com.ubtechinc.alpha.hardware.policy.OnnxMlp;
import com.ubtechinc.alpha.hardware.policy.PolicyManifest;
import com.ubtechinc.alpha.hardware.policy.PolicyRunner;
import com.ubtechinc.alpha.hardware.ubx.UbxPlayer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * ONNX policy 載入／運行（Microduck 式「policy.onnx ＋ manifest」部署，見 docs/onnx-policy.md）。
 *
 * <p>Policy 放在 {@code <externalFilesDir>/policies/<name>/}（{@code adb push}）：
 * {@code policy.onnx}、{@code manifest.json}、{@code selftest.json}、（walk／walk_ref／walk_lib／getup）{@code ref.json}；
 * 由 {@code scripts/policy_tool.py pack} 生成。推論由純 Java 的 {@link OnnxMlp} 做，迴圈由
 * {@link PolicyRunner} 在 {@link UbxPlayer#startTask} 的 play 線程跑，所以其他動作／
 * {@code ubx/stop} 自動搶佔（硬停，舵機保持末位姿）。</p>
 *
 * <p>安全預設：{@code policy/start} 預設 {@code dry=true}（只計算、不送 servo，排練用）；
 * 真機要明確 {@code dry=false}，而且 manifest 必須通過 sha256 吻合、selftest 通過、加速度計有數、
 * 命令位姿已知。Policy 永遠按自己訓練的 control_hz 跑；period &lt; 200ms（例如 50 Hz）的高頻
 * policy 真機要再加 {@code fast=true}（實驗：實機穩定性未驗證，靠 overrun 偵測自保）。</p>
 *
 * <p>多 policy 預載＋即時切換（Microduck 式 hot-swap）：{@code policy/load} 是「加入預載組（bank）」而不是取代，
 * 最多 {@link #MAX_BANK} 個／合共 {@link #MAX_BANK_BYTES} bytes（這個上限是 Alpha2 自己定的，Microduck 沒有公開硬上限）。
 * 同一時間只有一個 policy 控制機身；{@code policy/switch} 在運行中即時切換（下一格開頭生效，換入新 policy 的
 * period／速度包絡／ref，prev action 由上一個目標換算，見 {@link PolicyRunner}）。真機運行只會預載「有資格」
 * 的 policy（通過 sha256／selftest，非 fast 不含高頻 policy）；不合資格的會留在 bank 但不入 runner，切換被拒。</p>
 */
public final class PolicyCenter {
    private static final String TAG = "PolicyCenter";
    private static final int ACCEL_MAX_AGE_MS = 500;
    private static final long MAX_ONNX_BYTES = 4L * 1024 * 1024;
    private static final long MAX_SMALL_BYTES = 2L * 1024 * 1024;
    /** 預載組上限（Alpha2 自訂，防記憶體耗盡；每個 .onnx 另受 MAX_ONNX_BYTES 限制）。 */
    public static final int MAX_BANK = 8;
    public static final long MAX_BANK_BYTES = 16L * 1024 * 1024;

    private static final class Loaded {
        PolicyManifest man;
        OnnxMlp model;
        PolicyRunner.Ref ref;
        PolicyRunner.RefLib lib;   // walk_lib：動作庫參考（ref.json 嘅 lib／nominal／blend／deadband）
        String dir;
        boolean hashOk;          // manifest 有 sha256 且吻合
        boolean selftestOk;      // selftest.json 存在且全部在容差內
        boolean selftestPresent; // 有 selftest.json（面板上載沒有；有就必須過）
        String warnings = "";
        String selftestInfo = "";
        String realBlock = "";   // 非空＝不准真機（原因；不計 fast）
        boolean needsFast;       // period < 200ms：真機要 fast=true
        long onnxBytes;          // policy.onnx 檔案大小（bank 總量上限用）
        String fastBlock = "";   // 非空＝連 fast 都不准（例如 period < 20ms）
    }

    private final Context appContext;
    private final UbxPlayer ubxPlayer;
    private final DeviceStatus deviceStatus;

    /** 角色＝manifest 的 task：可以用「換 walk」代替記具體名。 */
    public static final String[] ROLES = {"stand", "walk", "walk_ref", "walk_lib", "getup_back", "getup_front"};
    /** 明確綁定：role → policy 名（未綁就用「最後載入的與角色 policy」）。同步靠 synchronized(this)。 */
    private final Map<String, String> roleBind = new HashMap<String, String>();
    /** 預載組（bank）：name → 已驗證的 policy。同步靠 synchronized(this)。 */
    private final Map<String, Loaded> bank = new LinkedHashMap<String, Loaded>();
    /** 選了的 policy：下一次 start 的目標；運行中跟住最近一次 switch，面板顯示用。 */
    private volatile Loaded loaded;
    private volatile PolicyRunner runner;
    private volatile boolean runnerDry = true;
    private volatile boolean runnerFast = false;
    private volatile float runSpeedOverride = 0f;   // 本次運行的覆寫（之後預載的 policy 都跟）
    private volatile float runTiltOverride = 0f;
    private volatile int runPeriodOverride = 0;       // 本次運行的決策週期覆寫（ms，0＝policy 自己的）
    private volatile String lastError = "";

    public PolicyCenter(Context context, UbxPlayer ubxPlayer, DeviceStatus deviceStatus) {
        this.appContext = context.getApplicationContext();
        this.ubxPlayer = ubxPlayer;
        this.deviceStatus = deviceStatus;
    }

    // -- 檔案 ---------------------------------------------------------------

    private File policiesDir() {
        File base = null;
        try {
            base = appContext.getExternalFilesDir(null);
        } catch (Throwable ignore) { /* fall through */ }
        if (base == null) base = appContext.getFilesDir();
        return new File(base, "policies");
    }

    private static byte[] readAll(File f, long max) throws Exception {
        if (!f.isFile()) throw new IllegalArgumentException("missing file: " + f.getName());
        if (f.length() > max) throw new IllegalArgumentException(f.getName() + " too large (" + f.length() + " > " + max + ")");
        InputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream((int) f.length());
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        } finally {
            try { in.close(); } catch (Exception ignore) { /* 忽略 */ }
        }
    }

    private static String hex(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    // -- 載入 ---------------------------------------------------------------

    private static PolicyManifest parseManifest(JSONObject o) {
        PolicyManifest m = new PolicyManifest();
        m.schema = o.optInt("schema", 1);
        m.name = o.optString("name", "");
        m.obs = o.optString("obs", "stand");
        m.task = o.optString("task", "");
        m.holdS = o.optDouble("hold_s", m.holdS);
        m.then = o.optString("then", "");
        m.gaitPeriodS = o.optDouble("gait_period_s", m.gaitPeriodS);
        m.defaultPose = o.optString("default_pose", "");
        JSONArray cm = o.optJSONArray("cmd_max");
        if (cm != null) {
            m.cmdMax = new double[cm.length()];
            for (int i = 0; i < m.cmdMax.length; i++) m.cmdMax[i] = cm.optDouble(i, -1);
        }
        m.obsDim = o.optInt("obs_dim", 0);
        m.actionDim = o.optInt("action_dim", 20);
        m.actScale = o.optDouble("act_scale", m.actScale);
        m.controlHz = o.optDouble("control_hz", 0);
        m.moveOverlap = o.optDouble("move_overlap", m.moveOverlap);
        m.accelAxes = o.optString("accel_axes", m.accelAxes);
        // 舊版上載時會將預設值 "+x+y+z"（有誤的軸映射）寫入 manifest.json：視為舊預設，改用新預設。
        if (Alpha2PolicyIo.LEGACY_ACCEL_AXES.equals(m.accelAxes)) m.accelAxes = Alpha2PolicyIo.DEFAULT_ACCEL_AXES;
        m.ref = o.optString("ref", "");
        m.maxSpeedDps = o.optDouble("max_speed_dps", m.maxSpeedDps);
        m.maxRunS = o.optInt("max_run_s", m.maxRunS);
        m.leaseMs = o.optInt("lease_ms", m.leaseMs);
        m.tiltLimitDeg = o.optDouble("tilt_limit_deg", m.tiltLimitDeg);
        m.sha256 = o.optString("onnx_sha256", "");
        m.notes = o.optString("notes", "");
        return m;
    }

    /** 載入並驗證；失敗 throw IllegalArgumentException（訊息直接回給 API）。 */
    private synchronized Loaded load(String name) throws Exception {
        if (!PolicyManifest.validName(name)) throw new IllegalArgumentException("bad policy name");
        File dir = new File(policiesDir(), name);
        if (!dir.isDirectory()) throw new IllegalArgumentException("policy not found: " + name
                + " (expected " + dir.getAbsolutePath() + ")");
        return loadFrom(dir, name);
    }

    private Loaded loadFrom(File dir, String name) throws Exception {
        Loaded l = new Loaded();
        l.dir = dir.getAbsolutePath();
        l.man = parseManifest(new JSONObject(new String(readAll(new File(dir, "manifest.json"), 64 * 1024), "UTF-8")));
        l.man.validate();
        if (!name.equals(l.man.name)) throw new IllegalArgumentException("manifest name '" + l.man.name + "' != directory '" + name + "'");
        byte[] onnx = readAll(new File(dir, "policy.onnx"), MAX_ONNX_BYTES);
        String digest = hex(MessageDigest.getInstance("SHA-256").digest(onnx));
        if (!l.man.sha256.isEmpty()) {
            if (!l.man.sha256.equals(digest)) throw new IllegalArgumentException("policy.onnx sha256 mismatch (manifest " + l.man.sha256 + ", file " + digest + ")");
            l.hashOk = true;
        }
        l.onnxBytes = onnx.length;
        l.model = OnnxMlp.load(onnx);
        if (l.model.inputDim() != l.man.obsDim) throw new IllegalArgumentException("model input " + l.model.inputDim() + " != manifest obs_dim " + l.man.obsDim);
        if (l.model.outputDim() != Alpha2PolicyIo.N) throw new IllegalArgumentException("model output " + l.model.outputDim() + " != 20");
        if (l.man.isUnified() && (!l.model.hasOutput("action") || !l.model.hasOutput("delta")
                || l.model.outputDim("action") != Alpha2PolicyIo.N || l.model.outputDim("delta") != Alpha2PolicyIo.N)) {
            throw new IllegalArgumentException("unified policy needs ONNX outputs 'action' and 'delta' (20 each), got " + l.model.outputNames());
        }
        if (l.man.isUnified() && "walk_lib".equals(l.man.effectiveTask())) {
            // walk_lib：ref.json 係動作庫（lib[7]＋nominal[3]＋blend／deadband），唔係單一 q 軌跡
            JSONObject r = new JSONObject(new String(readAll(new File(dir, l.man.ref), MAX_SMALL_BYTES), "UTF-8"));
            l.lib = parseRefLib(r);
        } else if ("walk".equals(l.man.obs) || "getup".equals(l.man.obs) || (l.man.isUnified() && !l.man.ref.isEmpty())) {
            JSONObject r = new JSONObject(new String(readAll(new File(dir, l.man.ref), MAX_SMALL_BYTES), "UTF-8"));
            JSONArray qa = r.getJSONArray("q");
            double[][] q = new double[qa.length()][];
            for (int i = 0; i < q.length; i++) {
                JSONArray row = qa.getJSONArray(i);
                q[i] = new double[row.length()];
                for (int j = 0; j < row.length(); j++) q[i][j] = row.getDouble(j);
            }
            if ("getup".equals(l.man.obs) || !l.man.lyingSide().isEmpty()) {
                // get-up：ref 不循環（播完維持末格）；loop 參數 runner 不用，填成全段。
                l.ref = new PolicyRunner.Ref(q, 0, q.length, r.optDouble("dt", 0.02));
            } else {
                JSONArray lp = r.getJSONArray("loop");
                l.ref = new PolicyRunner.Ref(q, lp.getInt(0), lp.getInt(1), r.optDouble("dt", 0.02));
            }
        }
        runSelftest(l, new File(dir, "selftest.json"));
        String[] why = new String[1];
        l.needsFast = l.man.periodMs() < PolicyManifest.MIN_PERIOD_MS;
        if (!l.man.realRunAllowed(why, true)) { l.fastBlock = why[0]; l.realBlock = why[0]; }
        else if (!l.hashOk) l.realBlock = "sha256 not verified";
        else if (!l.selftestPresent) l.realBlock = "no selftest.json: on-device output not cross-checked against onnxruntime (dry-run still allowed)";
        else if (!l.selftestOk) l.realBlock = "selftest failed: " + l.selftestInfo;
        // 沒有 selftest.json：可載入與 dry-run，但不准 real-run（有效 sha256 不等於輸出尺度／mapping 與訓練端對齊）。
        if (!l.selftestPresent) l.warnings = "no selftest.json: on-device output not cross-checked against onnxruntime";
        return l;
    }

    /** walk_lib ref.json：{nominal:[vx,vy,wz], blend, deadband, lib:[stand, fwd, back, left, right, turnl, turnr]}。 */
    private static final String[] LIB_NAMES = {"stand", "fwd", "back", "left", "right", "turnl", "turnr"};

    private static PolicyRunner.RefLib parseRefLib(JSONObject r) throws Exception {
        JSONArray la = r.getJSONArray("lib");
        if (la.length() != PolicyRunner.RefLib.N_ENTRIES) {
            throw new IllegalArgumentException("walk_lib ref.json lib needs " + PolicyRunner.RefLib.N_ENTRIES + " entries (stand + 6 actions), got " + la.length());
        }
        PolicyRunner.Ref[] ents = new PolicyRunner.Ref[PolicyRunner.RefLib.N_ENTRIES];
        for (int i = 0; i < ents.length; i++) {
            JSONObject e = la.getJSONObject(i);
            if (!LIB_NAMES[i].equals(e.optString("name", ""))) {
                throw new IllegalArgumentException("walk_lib ref.json lib[" + i + "].name must be " + LIB_NAMES[i] + ", got " + e.optString("name", ""));
            }
            if (i == 0) continue;
            JSONArray qa = e.getJSONArray("q");
            double[][] q = new double[qa.length()][];
            for (int a = 0; a < q.length; a++) {
                JSONArray row = qa.getJSONArray(a);
                q[a] = new double[row.length()];
                for (int b = 0; b < row.length(); b++) q[a][b] = row.getDouble(b);
            }
            JSONArray lp = e.getJSONArray("loop");
            ents[i] = new PolicyRunner.Ref(q, lp.getInt(0), lp.getInt(1), e.optDouble("dt", 0.02));
        }
        JSONArray na = r.getJSONArray("nominal");
        if (na.length() != 3) throw new IllegalArgumentException("walk_lib ref.json nominal needs 3 values");
        double[] nom = new double[3];
        for (int i = 0; i < 3; i++) nom[i] = na.getDouble(i);
        return new PolicyRunner.RefLib(ents, nom, r.optDouble("blend", 5.0), r.optDouble("deadband", 0.5));
    }

    /** 機上推論與 onnxruntime 對照（Microduck parity evidence 的機上版）。 */
    private static void runSelftest(Loaded l, File f) {
        try {
            if (!f.isFile()) { l.selftestInfo = "none"; return; }
            l.selftestPresent = true;
            JSONObject o = new JSONObject(new String(readAll(f, MAX_SMALL_BYTES), "UTF-8"));
            double tol = o.optDouble("tol", 2e-5);
            JSONArray cs = o.getJSONArray("cases");
            if (cs.length() == 0) { l.selftestInfo = "empty selftest"; return; }
            double worst = 0;
            for (int i = 0; i < cs.length(); i++) {
                JSONObject c = cs.getJSONObject(i);
                JSONArray oa = c.getJSONArray("obs"), aa = c.getJSONArray("action");
                float[] obs = new float[oa.length()];
                for (int j = 0; j < obs.length; j++) obs[j] = (float) oa.getDouble(j);
                float[] got = l.model.run(obs);
                if (got.length != aa.length()) { l.selftestInfo = "action length mismatch"; return; }
                for (int j = 0; j < got.length; j++) worst = Math.max(worst, Math.abs(got[j] - aa.getDouble(j)));
                JSONArray da = c.optJSONArray("delta");            // 統一格式：第二個輸出一樣要對得上
                if (da != null && l.model.hasOutput("delta")) {
                    float[] dg = l.model.runAll(obs).get("delta");
                    if (dg.length != da.length()) { l.selftestInfo = "delta length mismatch"; return; }
                    for (int j = 0; j < dg.length; j++) worst = Math.max(worst, Math.abs(dg[j] - da.getDouble(j)));
                }
            }
            l.selftestInfo = "max|err|=" + worst + " tol=" + tol + " cases=" + cs.length();
            l.selftestOk = worst <= tol;
        } catch (Exception e) {
            l.selftestInfo = "selftest error: " + e.getMessage();
        }
    }

    // -- 運行 ---------------------------------------------------------------

    private boolean running() {
        PolicyRunner r = runner;
        return r != null && r.isRunning();
    }

    /** 跌倒看門狗用：runner 現在有沒有 policy 在這裡控制機身。 */
    public boolean policyRunning() { return running(); }

    /** 真機（非 dry）時，這個 policy 可不可以入 runner：通過資格檢查，而且高頻 policy 要本次運行有 fast。 */
    /** 實際決策週期（ms）：有覆寫用覆寫，否則 policy 自己的。 */
    private static int effPeriodMs(Loaded b, int ov) { return ov > 0 ? ov : b.man.periodMs(); }

    private static boolean needsFastEff(Loaded b, int ov) { return effPeriodMs(b, ov) < PolicyManifest.MIN_PERIOD_MS; }

    private static boolean eligible(Loaded b, boolean dry, boolean fast, int ov) {
        return dry || (b.realBlock.isEmpty() && (!needsFastEff(b, ov) || fast));
    }

    private static String ineligibleReason(Loaded b, boolean fast, int ov) {
        if (!b.realBlock.isEmpty()) return b.realBlock;
        if (needsFastEff(b, ov) && !fast) return "high-rate (period " + effPeriodMs(b, ov) + " ms < " + PolicyManifest.MIN_PERIOD_MS
                + " ms floor) needs a run started with fast=true";
        return "";
    }

    /** 每個 policy 自己的 runner 設定（period／act_scale／ref／速度包絡…）；speed／tilt 覆寫套用於所有 slot。 */
    private PolicyRunner.Config buildConfig(Loaded l, boolean dry, float speedOverride, float tiltOverride) {
        PolicyRunner.Config c = new PolicyRunner.Config();
        PolicyManifest m = l.man;
        // Policy 永遠按自己的 control_hz 跑（不放慢）；非 fast 且 period < 200ms 的只可能是 dry（真機已擋）。
        c.periodMs = Math.max(m.periodMs(), dry ? 1 : PolicyManifest.FAST_MIN_PERIOD_MS);
        c.moveOverlap = (float) m.moveOverlap;
        c.actScale = m.actScale;
        c.obsDim = m.obsDim;
        c.axes = Alpha2PolicyIo.parseAxes(m.accelAxes);
        c.lo = new int[Alpha2PolicyIo.N];
        c.hi = new int[Alpha2PolicyIo.N];
        for (int i = 0; i < Alpha2PolicyIo.N; i++) {
            c.lo[i] = ApiValidator.servoCalMin(i + 1);
            c.hi[i] = ApiValidator.servoCalMax(i + 1);
        }
        c.maxSpeedDps = speedOverride > 0 ? speedOverride : m.maxSpeedDps;
        c.tiltLimitRad = Math.toRadians(tiltOverride > 0 ? tiltOverride : m.tiltLimitDeg);
        c.leaseMs = m.leaseMs;
        c.maxRunMs = m.maxRunS * 1000L;
        c.dry = dry;
        c.ref = l.ref;
        c.lib = l.lib;
        if (m.isUnified()) {
            c.unified = true;
            c.task = m.effectiveTask();
            c.zeroDefault = m.zeroDefault();
            c.accelObs = m.accelObs();   // obs 74：統一 obs ＋ 加速度計 block
            // 統一 stand／walk／walk_lib：起步前先由開機姿勢擺去基準姿勢（零位）；walk_ref 由 ref 第 0 格帶動（get-up 自己有 settle）。
            c.settleToBase = !"walk_ref".equals(c.task) && m.lyingSide().isEmpty();
            c.gaitPeriodS = m.gaitPeriodS;
            c.cmdMax = m.cmdMax.clone();
        }
        if (!m.lyingSide().isEmpty()) {
            c.getup = true;
            c.lying = m.lyingSide();
            if (m.isUnified()) {
                // 統一格式：T 個控制步（ceil((len-1)·dt/ctrl_dt)+1）＝ T·ctrl_dt/dt 格 ref
                double ctrlDt = 1.0 / m.controlHz;
                int steps = (int) Math.ceil((l.ref.frames() - 1) * l.ref.dtSec() / ctrlDt - 1e-9) + 1;
                c.getupEndFrames = steps * ctrlDt / l.ref.dtSec();
            }
            c.holdS = m.holdS;
            c.then = m.then;
            // 運行時間至少夠：settle（最長 6 s）＋ ref ＋ hold ＋ 餘裕，不要給 manifest 的 max_run_s 提早切斷起身動作。
            long need = (long) ((6.0 + l.ref.frames() * l.ref.dtSec() + m.holdS + 10.0) * 1000);
            if (c.maxRunMs < need) c.maxRunMs = need;
            // get-up policy 通常長過 manifest 預設 5 秒 lease：手動 policy/start
            // （沒有面板 heartbeat）都要行得完，不要中途 lease 停。
            if (c.leaseMs < need) c.leaseMs = need;
        }
        return c;
    }

    private synchronized HttpServer.ApiResponse start(String name, boolean dry, boolean fast, float speedOverride, float tiltOverride, int periodOverride,
                                                      boolean autoRecover, int recoverMax, int recoverDwellMs) {
        // 可選 name：由預載組選起步 policy（運行中再叫 start 只是續租約，不改選選——要換就用 policy/switch）。
        if (name != null && !name.isEmpty() && !running()) {
            Loaded pick = bank.get(name);
            if (pick == null) return HttpServer.ApiResponse.badRequest("policy not preloaded: " + name + " (policy/load first)");
            loaded = pick;
        }
        Loaded l = loaded;
        if (l == null) return HttpServer.ApiResponse.badRequest("no policy loaded (policy/load first)");
        if (running()) { runner.beat(); return statusResponse(); }   // 與 walk/start 一樣：再叫即續租約
        if (!MainActivity.isBootServoReady()) return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"booting\"}");
        final DirectChestController chest = HardwareDirectManager.get(appContext).chest();
        if (!dry) {
            if (!l.realBlock.isEmpty()) return HttpServer.ApiResponse.badRequest("real run refused: " + l.realBlock + " (use dry=true to rehearse)");
            if (needsFastEff(l, periodOverride) && !fast) return HttpServer.ApiResponse.badRequest("real run refused: high-rate (period "
                    + effPeriodMs(l, periodOverride) + " ms < " + PolicyManifest.MIN_PERIOD_MS
                    + " ms stable-gait floor) needs fast=true (experimental; keep the robot supported/harnessed, start with a low max_speed_dps)");
            if (!chest.isAvailable()) return HttpServer.ApiResponse.error("chest not available");
            if (!ubxPlayer.poseKnown()) return HttpServer.ApiResponse.badRequest("servo pose unknown: stand up first (boot stand-up or play an action)");
        }
        if (!deviceStatus.hasAccelerometer()) return HttpServer.ApiResponse.error("no accelerometer sensor on this device");
        if (!deviceStatus.isAccelerometerEnabled()) {
            Map<String, String> q = new HashMap<String, String>();
            q.put("on", "true");
            deviceStatus.accelerometerSet(q);
        }
        PolicyManifest m = l.man;
        PolicyRunner.Config c = buildConfig(l, dry, speedOverride, tiltOverride);
        // 預載組裡面全部合資格的 policy 一起入 runner（起步那個一定合資格：上面已擋）。
        List<PolicyRunner.Slot> slots = new ArrayList<PolicyRunner.Slot>();
        for (Loaded b : bank.values()) {
            if (!eligible(b, dry, fast, periodOverride)) continue;
            slots.add(new PolicyRunner.Slot(b.man.name, b.model, b == l ? c : buildConfig(b, dry, speedOverride, tiltOverride)));
        }
        final boolean fdry = dry;
        PolicyRunner r;
        try {
            r = new PolicyRunner(slots, m.name, new PolicyRunner.Sender() {
                @Override public boolean send(int[] angles, int timeMs) {
                    try {
                        if (chest.playAllServos(angles, (short) timeMs)) {
                            ubxPlayer.notePose(angles);          // 命令位姿追蹤（成功先記）
                            return true;
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "send failed: " + e.getMessage());
                    }
                    return false;
                }
            }, new PolicyRunner.AccelSource() {
                @Override public double[] accel() { return deviceStatus.accelSmoothed(ACCEL_MAX_AGE_MS); }
            }, new PolicyRunner.PoseSource() {
                @Override public int[] pose() {
                    int[] p = ubxPlayer.pose();
                    // dry 排練：位姿未知就當在預設站姿（反正不送 servo）
                    return p != null ? p : (fdry ? Alpha2PolicyIo.servoDefault() : null);
                }
            });
        } catch (IllegalArgumentException e) {
            return HttpServer.ApiResponse.badRequest(e.getMessage());
        }
        // 跌倒自動起身（opt-in）：用角色解析 getup_back／getup_front，要在 runner 裡面（真機＝合資格）才算。
        if (autoRecover) {
            Loaded lb = resolveRole("getup_back"), lf = resolveRole("getup_front");
            String back = null, front = null;
            for (PolicyRunner.Slot sl : slots) {
                if (lb != null && sl.name.equals(lb.man.name)) back = sl.name;
                if (lf != null && sl.name.equals(lf.man.name)) front = sl.name;
            }
            if (back == null && front == null) {
                return HttpServer.ApiResponse.badRequest("auto_recover: no eligible getup_back/getup_front policy in the preload bank"
                        + " (a real run needs fast=true for 50 Hz get-up policies)");
            }
            try {
                r.enableAutoRecover(back, front, recoverMax);
                r.setRecoverTiming(recoverDwellMs, Math.max(10000, recoverDwellMs * 4L));
            } catch (IllegalArgumentException e) {
                return HttpServer.ApiResponse.badRequest(e.getMessage());
            }
        }
        // 普通動作播放中：搶佔（與 WalkCenter 一致）。
        if (ubxPlayer.isPlaying()) ubxPlayer.stop();
        final PolicyRunner fr = r;
        if (periodOverride > 0) fr.requestPeriod(periodOverride);
        final boolean quiet = !dry && fast;        // fast＝實驗高頻模式：關閉每幀 TX log（切換後可能跑 20ms policy）
        Runnable task = new Runnable() {
            @Override public void run() {
                try {
                    // 高頻控制：提高線程優先級、關閉每幀 TX log；結束必還原。
                    try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY); }
                    catch (Throwable ignore) { /* 盡力而為 */ }
                    if (quiet) chest.setQuietTx(true);
                    fr.run();
                } finally {
                    // adb logcat -s PolicyCenter 看結束原因（面板亦會顯示）
                    float[][] tr = fr.trace();
                    float[] last = tr.length > 0 ? tr[tr.length - 1] : null;
                    Log.i(TAG, "policy end reason=" + fr.endReason() + " steps=" + fr.steps()
                            + (last != null ? " lastTilt=" + last[1] + " lastAccel=" + last[5] + "," + last[6] + "," + last[7] : ""));
                    if (quiet) chest.setQuietTx(false);
                }
            }
        };
        fr.markStarting();     // 回應 status 前就要見到 running=true（見 PolicyRunner.markStarting）
        if (!ubxPlayer.startTask("policy:" + m.name + (dry ? " (dry)" : "") + (fast ? " [fast]" : ""), task)) {
            fr.cancelStart();
            lastError = ubxPlayer.lastError();
            return HttpServer.ApiResponse.error("cannot start policy: " + lastError);
        }
        runner = r;
        runnerDry = dry;
        runnerFast = fast;
        runSpeedOverride = speedOverride;
        runTiltOverride = tiltOverride;
        runPeriodOverride = periodOverride;
        lastError = "";
        return statusResponse();
    }


    // -- 預載組（bank）-------------------------------------------------------

    /** 這個 policy 現在是否運行會話裡面正在用／正在排切換的目標（正在用的不准取代／移除）。 */
    private boolean inUse(String name) {
        PolicyRunner r = runner;
        return r != null && r.isRunning() && (name.equals(r.activeName()) || name.equals(r.pendingSwitch()));
    }

    /** 檢查加入 l 會不會超出預載組上限（不改任何東西）。呼叫者持鎖。 */
    private void bankCheck(Loaded l) {
        String n = l.man.name;
        if (!bank.containsKey(n) && bank.size() >= MAX_BANK) {
            throw new IllegalArgumentException("preload bank full (" + MAX_BANK + " policies): policy/unload one first");
        }
        long total = l.onnxBytes;
        for (Loaded b : bank.values()) if (!b.man.name.equals(n)) total += b.onnxBytes;
        if (total > MAX_BANK_BYTES) {
            throw new IllegalArgumentException("preload bank too large (" + total + " > " + MAX_BANK_BYTES + " bytes of .onnx): policy/unload one first");
        }
    }

    /** 加入／取代預載組；運行中同步入 runner（取代同名閒置 slot；正在用的 policy 不准取代）。呼叫者持鎖。 */
    private void bankPut(Loaded l) {
        bankCheck(l);
        String n = l.man.name;
        PolicyRunner r = runner;
        if (r != null && r.isRunning()) {
            try {
                if (eligible(l, runnerDry, runnerFast, runPeriodOverride)) {
                    r.putSlot(new PolicyRunner.Slot(n, l.model, buildConfig(l, runnerDry, runSpeedOverride, runTiltOverride)));
                } else {
                    r.removeSlot(n);        // 新版不合資格：舊版都不應該留在 runner
                }
            } catch (IllegalStateException e) {
                throw new IllegalArgumentException("policy '" + n + "' is in use by the running session: policy/switch to another one first");
            }
        }
        bank.put(n, l);
    }

    /** 角色對應的 policy：有明確綁定（而且還在預載組、角色吻合）就用它，否則用最後載入的與角色 policy。呼叫者持鎖。 */
    private Loaded resolveRole(String role) {
        String bound = roleBind.get(role);
        if (bound != null) {
            Loaded b = bank.get(bound);
            if (b != null && role.equals(b.man.effectiveTask())) return b;
        }
        Loaded found = null;
        for (Loaded b : bank.values()) if (role.equals(b.man.effectiveTask())) found = b;
        return found;
    }

    /** name／role 二選一：回傳 policy 名；兩個都沒有回 ""；錯誤時 throw IllegalArgumentException（dispatcher 轉 400）。 */
    private String nameOrRole(Map<String, String> query) {
        String name = ApiValidator.optional(query, "name", "");
        String role = ApiValidator.optionalEnum(query, "role", ROLES, "");
        if (!name.isEmpty() && !role.isEmpty()) throw new IllegalArgumentException("give either 'name' or 'role', not both");
        if (role.isEmpty()) return name;
        synchronized (this) {
            Loaded l = resolveRole(role);
            if (l == null) throw new IllegalArgumentException("no preloaded policy with role " + role + " (policy/load one whose manifest task is " + role + ")");
            return l.man.name;
        }
    }

    /** 由預載組（與運行中的 runner）移除；呼叫者持鎖，並且已經確認不是正在用。 */
    private void bankRemove(String name) {
        PolicyRunner r = runner;
        if (r != null && r.isRunning()) {
            try { r.removeSlot(name); } catch (IllegalStateException e) { /* inUse 已擋；競態下保守保留 */ return; }
        }
        bank.remove(name);
        java.util.Iterator<Map.Entry<String, String>> bi = roleBind.entrySet().iterator();
        while (bi.hasNext()) if (name.equals(bi.next().getValue())) bi.remove();
        Loaded cur = loaded;
        if (cur != null && name.equals(cur.man.name)) {
            loaded = bank.isEmpty() ? null : bank.values().iterator().next();
        }
    }

    // -- 上載／刪除（面板 ONNX 輸入介面）-----------------------------------------

    private static final String[] KNOWN = {"policy.onnx", "ref.json", "manifest.json", "selftest.json"};

    private static byte[] readCapped(java.io.InputStream in, long max, String what) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > max) throw new IllegalArgumentException(what + " too large (> " + max + " bytes)");
            bo.write(buf, 0, n);
        }
        return bo.toByteArray();
    }

    private static void deleteRecursive(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursive(k);
        f.delete();
    }

    private static String baseName(String entry) {
        int i = Math.max(entry.lastIndexOf('/'), entry.lastIndexOf('\\'));
        return (i >= 0 ? entry.substring(i + 1) : entry).toLowerCase(java.util.Locale.US);
    }

    /**
     * /upload/policy?name=…&amp;kind=zip|onnx[&amp;obs=&amp;control_hz=&amp;act_scale=&amp;max_speed_dps=&amp;accel_axes=]。
     * kind=zip：zip 內取 policy.onnx（或唯一一個 *.onnx）、ref.json、manifest.json、selftest.json，其他檔
     * （model.zip、meta.json、*.pth…）一律不讀；kind=onnx：body 就是 .onnx。沒有 manifest 就按參數生成
     * （obs 缺省由模型輸入維度推斷 43/65）。sha256 由 server 計；上載即載入（驗證通過先覆蓋舊目錄）。
     */
    public HttpServer.ApiResponse handleUpload(Map<String, String> query, byte[] body) {
        try {
            String name = ApiValidator.require(query, "name");
            if (!PolicyManifest.validName(name)) return HttpServer.ApiResponse.badRequest("bad policy name");
            if (inUse(name)) return HttpServer.ApiResponse.badRequest("policy '" + name + "' is in use by the running session: switch away or stop it before replacing it");
            String kind = ApiValidator.optionalEnum(query, "kind", new String[] {"zip", "onnx"}, "zip");
            Map<String, byte[]> files = new HashMap<String, byte[]>();
            if ("onnx".equals(kind)) {
                if (body.length > MAX_ONNX_BYTES) return HttpServer.ApiResponse.badRequest("policy.onnx too large");
                files.put("policy.onnx", body);
            } else {
                ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(body));
                byte[] otherOnnx = null;
                int entries = 0;
                ZipEntry e;
                while ((e = zin.getNextEntry()) != null) {
                    if (++entries > 64) return HttpServer.ApiResponse.badRequest("zip has too many entries");
                    if (e.isDirectory()) continue;
                    String bn = baseName(e.getName());
                    boolean known = false;
                    for (String k : KNOWN) if (k.equals(bn)) known = true;
                    boolean isOnnx = bn.endsWith(".onnx");
                    if (!known && !isOnnx) continue;                    // 其他檔不讀（防 zip bomb／model.zip）
                    byte[] data = readCapped(zin, "policy.onnx".equals(bn) || isOnnx ? MAX_ONNX_BYTES : MAX_SMALL_BYTES, bn);
                    if (known) files.put(bn, data);
                    else if (otherOnnx == null) otherOnnx = data;
                    else return HttpServer.ApiResponse.badRequest("zip has more than one .onnx (name it policy.onnx)");
                }
                if (!files.containsKey("policy.onnx") && otherOnnx != null) files.put("policy.onnx", otherOnnx);
            }
            byte[] onnx = files.get("policy.onnx");
            if (onnx == null) return HttpServer.ApiResponse.badRequest("no policy.onnx in upload");
            String digest = hex(MessageDigest.getInstance("SHA-256").digest(onnx));

            JSONObject man;
            if (files.containsKey("manifest.json")) {
                man = new JSONObject(new String(files.get("manifest.json"), "UTF-8"));
                String have = man.optString("onnx_sha256", "");
                if (!have.isEmpty() && !have.equals(digest)) return HttpServer.ApiResponse.badRequest("manifest onnx_sha256 does not match policy.onnx");
            } else {
                OnnxMlp probe;
                try { probe = OnnxMlp.load(onnx); }
                catch (IllegalArgumentException ex) { return HttpServer.ApiResponse.badRequest("not a supported ONNX policy: " + ex.getMessage()); }
                String obs = ApiValidator.optionalEnum(query, "obs", new String[] {"auto", "stand", "walk"}, "auto");
                if ("auto".equals(obs)) {
                    obs = probe.inputDim() == Alpha2PolicyIo.OBS_WALK ? "walk"
                            : probe.inputDim() == Alpha2PolicyIo.OBS_STAND ? "stand" : "";
                    if (obs.isEmpty()) return HttpServer.ApiResponse.badRequest("model input " + probe.inputDim() + " is neither 43 (stand) nor 65 (walk)");
                }
                man = new JSONObject();
                man.put("schema", 1);
                man.put("obs", obs);
                man.put("obs_dim", "walk".equals(obs) ? Alpha2PolicyIo.OBS_WALK : Alpha2PolicyIo.OBS_STAND);
                man.put("action_dim", Alpha2PolicyIo.N);
                // float→double 會出 0.20000000298…：經字串轉回十進位。
                man.put("act_scale", dec(ApiValidator.optionalFloatRange(query, "act_scale", 0.01f, 0.6f, "walk".equals(obs) ? 0.2f : 0.3f)));
                man.put("control_hz", dec(ApiValidator.optionalFloatRange(query, "control_hz", 0.1f, 100f, 50f)));
                man.put("max_speed_dps", dec(ApiValidator.optionalFloatRange(query, "max_speed_dps", 10f, (float) PolicyManifest.MAX_SPEED_DPS_CAP, 90f)));
                man.put("accel_axes", ApiValidator.optional(query, "accel_axes", Alpha2PolicyIo.DEFAULT_ACCEL_AXES));
                if ("walk".equals(obs)) man.put("ref", "ref.json");
                man.put("notes", "uploaded via web panel");
            }
            man.put("name", name);
            man.put("onnx_sha256", digest);

            File root = policiesDir();
            File staging = new File(root, "." + name + ".staging");
            if (staging.exists()) deleteRecursive(staging);
            if (!staging.mkdirs()) return HttpServer.ApiResponse.error("cannot create " + staging.getAbsolutePath());
            boolean committed = false;
            try {
                writeFile(new File(staging, "policy.onnx"), onnx);
                writeFile(new File(staging, "manifest.json"), man.toString(2).getBytes("UTF-8"));
                if (files.containsKey("ref.json")) writeFile(new File(staging, "ref.json"), files.get("ref.json"));
                if (files.containsKey("selftest.json")) writeFile(new File(staging, "selftest.json"), files.get("selftest.json"));
                Loaded l;
                synchronized (this) {
                    l = loadFrom(staging, name);            // 驗證（結構／算子／ref／sha）過先覆蓋舊目錄
                    bankCheck(l);                           // 預載組超限就不要動舊目錄
                    // 解壓＋驗證要數秒：開頭嗰次 inUse() 檢查之後，用戶可能已經 start／switch 去同名 policy，覆蓋前鎖內重驗。
                    if (inUse(name)) return HttpServer.ApiResponse.badRequest("policy '" + name + "' started being used while uploading; stop or switch away and upload again");
                    File dst = new File(root, name);
                    if (dst.exists()) deleteRecursive(dst);
                    if (!staging.renameTo(dst)) return HttpServer.ApiResponse.error("cannot move policy into place");
                    committed = true;
                    l.dir = dst.getAbsolutePath();
                    bankPut(l);
                    // 閒置：選這個做下次起步；運行中：只加入預載組（要用就 policy/switch）。
                    if (!running() || (loaded != null && name.equals(loaded.man.name))) loaded = l;
                    lastError = "";
                }
            } finally {
                if (!committed) deleteRecursive(staging);
            }
            return statusResponse();
        } catch (IllegalArgumentException e) {
            lastError = String.valueOf(e.getMessage());
            return HttpServer.ApiResponse.badRequest(lastError);
        } catch (Exception e) {
            Log.w(TAG, "policy upload failed", e);
            lastError = String.valueOf(e);
            return HttpServer.ApiResponse.error("upload failed: " + lastError);
        }
    }

    private static double dec(float f) { return Double.parseDouble(Float.toString(f)); }

    private static void writeFile(File f, byte[] data) throws Exception {
        FileOutputStream out = new FileOutputStream(f);
        try { out.write(data); out.getFD().sync(); } finally { out.close(); }
    }

    /** policy/delete?name=：刪除機上 policy 目錄（正在跑不准）。 */
    public HttpServer.ApiResponse deleteResponse(Map<String, String> query) {
        String name = ApiValidator.require(query, "name");
        if (!PolicyManifest.validName(name)) return HttpServer.ApiResponse.badRequest("bad policy name");
        if (inUse(name)) return HttpServer.ApiResponse.badRequest("policy '" + name + "' is in use by the running session: switch away or stop it first");
        synchronized (this) {
            File dir = new File(policiesDir(), name);
            if (!dir.isDirectory()) return HttpServer.ApiResponse.badRequest("policy not found: " + name);
            deleteRecursive(dir);
            bankRemove(name);
        }
        return listResponse();
    }

    // -- HTTP ---------------------------------------------------------------

    public HttpServer.ApiResponse listResponse() {
        File[] ds = policiesDir().listFiles();
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        if (ds != null) {
            Arrays.sort(ds);
            for (File d : ds) {
                if (d.isDirectory() && PolicyManifest.validName(d.getName()) && new File(d, "manifest.json").isFile()) {
                    if (!first) sb.append(',');
                    sb.append('"').append(JsonUtil.esc(d.getName())).append('"');
                    first = false;
                }
            }
        }
        StringBuilder pre = new StringBuilder("[");
        synchronized (this) {
            boolean f2 = true;
            for (String n : bank.keySet()) {
                if (!f2) pre.append(',');
                pre.append('"').append(JsonUtil.esc(n)).append('"');
                f2 = false;
            }
        }
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"dir\":\"" + JsonUtil.esc(policiesDir().getAbsolutePath())
                + "\",\"policies\":" + sb.append(']') + ",\"loaded\":" + pre.append(']') + "}");
    }

    public HttpServer.ApiResponse loadResponse(Map<String, String> query) {
        String name = ApiValidator.require(query, "name");
        if (inUse(name)) return HttpServer.ApiResponse.badRequest("policy '" + name + "' is in use by the running session: switch away or stop it before reloading it");
        try {
            synchronized (this) {
                Loaded l = load(name);
                bankPut(l);                                  // 加入預載組（不取代其他已載入的）
                if (!running() || (loaded != null && name.equals(loaded.man.name))) loaded = l;
            }
            lastError = "";
        } catch (IllegalArgumentException e) {
            lastError = String.valueOf(e.getMessage());
            return HttpServer.ApiResponse.badRequest(lastError);
        } catch (Exception e) {
            lastError = String.valueOf(e);
            Log.w(TAG, "load failed", e);
            return HttpServer.ApiResponse.error("load failed: " + lastError);
        }
        return statusResponse();
    }

    /**
     * policy/switch?name=：即時切換去預載組裡面的另一個 policy（Microduck 式 hot-swap）。
     * 運行中：在下一格開頭生效（回應當刻 status 會見到 pendingSwitch，之後 active 變成新名）；
     * 真機運行只可以切去「有資格」的 policy。閒置：只是選這個做下次 policy/start 的目標。
     */
    public HttpServer.ApiResponse switchResponse(Map<String, String> query) {
        String name = nameOrRole(query);
        if (name.isEmpty()) return HttpServer.ApiResponse.badRequest("name or role required");
        synchronized (this) {
            Loaded l = bank.get(name);
            if (l == null) return HttpServer.ApiResponse.badRequest("policy not preloaded: " + name + " (policy/load first)");
            PolicyRunner r = runner;
            if (r != null && r.isRunning()) {
                if (!eligible(l, runnerDry, runnerFast, runPeriodOverride)) {
                    return HttpServer.ApiResponse.badRequest("switch refused: " + ineligibleReason(l, runnerFast, runPeriodOverride));
                }
                String err = r.requestSwitch(name);
                if (!err.isEmpty()) return HttpServer.ApiResponse.badRequest("switch refused: " + err);
            }
            loaded = l;
            lastError = "";
        }
        return statusResponse();
    }

    /**
     * policy/period?ms=：運行中即時改決策週期（50..500 ms；0＝清除覆寫，用回各 policy 自己的 period）。
     * 下一格開頭生效；ref 仍按真實時間前進，所以動作軌跡連續，只是「幾耐決定一次」變。真機非 fast 運行不准低過 200 ms
     * （與 policy/start 一樣），亦不准清除覆寫令有 policy 跌回去自己的高頻 period。
     */
    public HttpServer.ApiResponse periodResponse(Map<String, String> query) {
        int ms = ApiValidator.optionalInt(query, "ms", -1);
        if (ms != 0 && (ms < 50 || ms > 500)) return HttpServer.ApiResponse.badRequest("ms must be 0 (policy's own period) or 50..500");
        synchronized (this) {
            PolicyRunner r = runner;
            if (r == null || !r.isRunning()) return HttpServer.ApiResponse.badRequest("not running (set period_ms on policy/start to start with an override)");
            if (!runnerDry && !runnerFast) {
                if (ms > 0 && ms < PolicyManifest.MIN_PERIOD_MS) {
                    return HttpServer.ApiResponse.badRequest("period " + ms + " ms < " + PolicyManifest.MIN_PERIOD_MS
                            + " ms needs a run started with fast=true");
                }
                if (ms == 0) {
                    for (String n : r.slotNames()) {
                        Loaded b = bank.get(n);
                        if (b != null && b.man.periodMs() < PolicyManifest.MIN_PERIOD_MS) {
                            return HttpServer.ApiResponse.badRequest("policy '" + n + "' has its own period " + b.man.periodMs()
                                    + " ms < " + PolicyManifest.MIN_PERIOD_MS + " ms: keep an override >= 200 or restart with fast=true");
                        }
                    }
                }
            }
            String err = r.requestPeriod(ms);
            if (!err.isEmpty()) return HttpServer.ApiResponse.badRequest(err);
            runPeriodOverride = ms;
            lastError = "";
        }
        return statusResponse();
    }

    /**
     * policy/role?role=&name=：綁定角色（stand／walk／walk_ref／walk_lib／getup_back／getup_front）去預載組裡面一個 policy（task 要吻合）；
     * name 留空＝解除綁定（之後用「最後載入的與角色 policy」）。之後 policy/switch?role=walk 就不必記具體名。
     */
    public HttpServer.ApiResponse roleResponse(Map<String, String> query) {
        String role = ApiValidator.optionalEnum(query, "role", ROLES, "");
        if (role.isEmpty()) return HttpServer.ApiResponse.badRequest("role required (" + java.util.Arrays.toString(ROLES) + ")");
        String name = ApiValidator.optional(query, "name", "");
        synchronized (this) {
            if (name.isEmpty()) {
                roleBind.remove(role);
            } else {
                Loaded b = bank.get(name);
                if (b == null) return HttpServer.ApiResponse.badRequest("policy not preloaded: " + name + " (policy/load first)");
                if (!role.equals(b.man.effectiveTask())) {
                    return HttpServer.ApiResponse.badRequest("policy '" + name + "' has task " + b.man.effectiveTask() + ", not " + role);
                }
                roleBind.put(role, name);
            }
        }
        return statusResponse();
    }

    /**
     * policy/command?vx=&vy=&wz=：速度指令（vx m/s 向前、vy m/s 向左、wz rad/s 逆時針），給統一格式的 walk／walk_lib policy。
     * 各軸按該 policy 的 cmd_max 截斷；指令要持續更新，超過 commandTimeoutMs（預設 1500 ms）沒有更新就自動歸零。
     * 只在運行中接受；非 walk／walk_lib policy 會忽略指令（obs 裡面是 0）。全部留空／0＝停（walk_lib＝揀 stand 動作）。
     */
    public HttpServer.ApiResponse commandResponse(Map<String, String> query) {
        float vx = ApiValidator.optionalFloatRange(query, "vx", -2.0, 2.0, 0f);
        float vy = ApiValidator.optionalFloatRange(query, "vy", -2.0, 2.0, 0f);
        float wz = ApiValidator.optionalFloatRange(query, "wz", -4.0, 4.0, 0f);
        PolicyRunner r = runner;
        if (r == null || !r.isRunning()) return HttpServer.ApiResponse.badRequest("not running");
        r.setCommand(vx, vy, wz);
        return statusResponse();
    }

    /** policy/unload?name=：由預載組移除（磁碟檔案保留）。運行中正在用／正在排切換的不准。 */
    public HttpServer.ApiResponse unloadResponse(Map<String, String> query) {
        String name = ApiValidator.require(query, "name");
        if (!PolicyManifest.validName(name)) return HttpServer.ApiResponse.badRequest("bad policy name");
        synchronized (this) {
            if (inUse(name)) return HttpServer.ApiResponse.badRequest("policy '" + name + "' is in use by the running session: switch away first");
            if (!bank.containsKey(name)) return HttpServer.ApiResponse.badRequest("policy not preloaded: " + name);
            bankRemove(name);
        }
        return statusResponse();
    }

    /** policy/start：dry 預設 true（排練）；真機 dry=false。已經正在跑＝續租約。 */
    public HttpServer.ApiResponse startResponse(Map<String, String> query) {
        boolean dry = ApiValidator.optionalBoolean(query, "dry", true);
        boolean fast = ApiValidator.optionalBoolean(query, "fast", false);
        // 速度包絡覆寫（°/s）：逐步加大去測試，不必重新打包；0＝用 manifest 值。
        float sp = ApiValidator.optionalFloatRange(query, "max_speed_dps", 10, PolicyManifest.MAX_SPEED_DPS_CAP, 0f);
        float tilt = ApiValidator.optionalFloatRange(query, "tilt_limit_deg", 10, 60, 0f);
        // 決策週期覆寫（ms）：50..500，用來試測 policy 幾慢還穩；0／不填＝用 policy 自己的 control_hz。
        int period = ApiValidator.optionalIntRange(query, "period_ms", 50, 500, 0);
        // 跌倒自動起身（opt-in，預設關）：跌低並穩定躺住就切去預載的 getup_back／getup_front policy。
        boolean autoRecover = ApiValidator.optionalBoolean(query, "auto_recover", false);
        int recoverMax = ApiValidator.optionalIntRange(query, "recover_max", 1, 5, 2);
        int recoverDwell = ApiValidator.optionalIntRange(query, "recover_dwell_ms", 500, 10000, 1500);
        return start(nameOrRole(query), dry, fast, sp, tilt, period, autoRecover, recoverMax, recoverDwell);
    }

    /**
     * policy/beat：只是續租約並回狀態；沒有運行就什麼都不做（不會啟動）——面板心跳專用，
     * 避免用 policy/start 做心跳時在 policy 剛結束的一刻意外重新開跑。
     */
    public HttpServer.ApiResponse beatResponse() {
        PolicyRunner r = runner;
        if (r != null && r.isRunning()) r.beat();
        return statusResponse();
    }

    /** policy/stop：硬停（舵機保持末位姿）。只停 policy，不會碰其他播放。 */
    public HttpServer.ApiResponse stopResponse() {
        if (running()) ubxPlayer.stop();
        return statusResponse();
    }

    private static String arr(float[] a) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < a.length; i++) { if (i > 0) sb.append(','); sb.append(a[i]); }
        return sb.append(']').toString();
    }

    private static String arr(int[] a) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < a.length; i++) { if (i > 0) sb.append(','); sb.append(a[i]); }
        return sb.append(']').toString();
    }

    public HttpServer.ApiResponse statusResponse() {
        Loaded l = loaded;
        PolicyRunner r = runner;
        boolean run = r != null && r.isRunning();
        StringBuilder sb = new StringBuilder("{\"ok\":true");
        sb.append(",\"loaded\":").append(l != null);
        if (l != null) {
            PolicyManifest m = l.man;
            sb.append(",\"name\":\"").append(JsonUtil.esc(m.name)).append('"');
            sb.append(",\"obs\":\"").append(m.obs).append("\",\"obsDim\":").append(m.obsDim);
            sb.append(",\"controlHz\":").append(m.controlHz).append(",\"periodMs\":").append(m.periodMs());
            sb.append(",\"actScale\":").append(m.actScale);
            sb.append(",\"hashVerified\":").append(l.hashOk);
            sb.append(",\"selftestOk\":").append(l.selftestOk);
            sb.append(",\"selftestPresent\":").append(l.selftestPresent);
            sb.append(",\"warnings\":\"").append(JsonUtil.esc(l.warnings)).append('"');
            sb.append(",\"selftest\":\"").append(JsonUtil.esc(l.selftestInfo)).append('"');
            sb.append(",\"realRunAllowed\":").append(l.realBlock.isEmpty());
            sb.append(",\"realRunBlock\":\"").append(JsonUtil.esc(l.realBlock)).append('"');
            sb.append(",\"needsFast\":").append(l.needsFast);
        }
        sb.append(",\"running\":").append(run);
        sb.append(",\"dry\":").append(runnerDry);
        sb.append(",\"fast\":").append(runnerFast);
        // 預載組：每個 policy 一項（active＝運行會話現在控制機身；selected＝下次起步／最近選的；inRun＝已入 runner）
        String activeNow = r != null ? r.activeName() : "";
        List<String> inRunNames = run ? r.slotNames() : new ArrayList<String>();
        sb.append(",\"bankMax\":").append(MAX_BANK).append(",\"bank\":[");
        synchronized (this) {
            boolean firstB = true;
            for (Loaded b : bank.values()) {
                PolicyManifest bm = b.man;
                if (!firstB) sb.append(',');
                firstB = false;
                sb.append("{\"name\":\"").append(JsonUtil.esc(bm.name)).append('"');
                sb.append(",\"obs\":\"").append(bm.obs).append("\",\"obsDim\":").append(bm.obsDim);
                sb.append(",\"task\":\"").append(JsonUtil.esc(bm.effectiveTask())).append('"');
                sb.append(",\"then\":\"").append(JsonUtil.esc(bm.then)).append('"');
                if (bm.isUnified()) {
                    sb.append(",\"cmdMax\":[").append(bm.cmdMax[0]).append(',').append(bm.cmdMax[1]).append(',').append(bm.cmdMax[2]).append(']');
                    sb.append(",\"defaultPose\":\"").append(bm.effectiveDefaultPose()).append('"');
                }
                sb.append(",\"controlHz\":").append(bm.controlHz).append(",\"periodMs\":").append(bm.periodMs());
                sb.append(",\"actScale\":").append(bm.actScale);
                sb.append(",\"needsFast\":").append(b.needsFast);
                sb.append(",\"realRunAllowed\":").append(b.realBlock.isEmpty());
                sb.append(",\"realRunBlock\":\"").append(JsonUtil.esc(b.realBlock)).append('"');
                sb.append(",\"selected\":").append(l != null && bm.name.equals(l.man.name));
                sb.append(",\"active\":").append(run && bm.name.equals(activeNow));
                sb.append(",\"inRun\":").append(inRunNames.contains(bm.name));
                sb.append('}');
            }
        }
        sb.append(']');
        // 角色（manifest task）對應現在哪個 policy：明確綁定優先，否則最後載入的與角色 policy；沒有＝空字串
        synchronized (this) {
            sb.append(",\"roles\":{");
            for (int i = 0; i < ROLES.length; i++) {
                Loaded rb = resolveRole(ROLES[i]);
                if (i > 0) sb.append(',');
                sb.append('"').append(ROLES[i]).append("\":\"").append(rb == null ? "" : JsonUtil.esc(rb.man.name)).append('"');
            }
            sb.append('}');
        }
        sb.append(",\"accelAvailable\":").append(deviceStatus.hasAccelerometer());
        sb.append(",\"accelEnabled\":").append(deviceStatus.isAccelerometerEnabled());
        if (r != null) {
            sb.append(",\"steps\":").append(r.steps());
            sb.append(",\"tiltDeg\":").append(String.format(java.util.Locale.US, "%.2f", r.tiltDeg()));
            sb.append(",\"inferUs\":").append(r.lastInferUs());
            sb.append(",\"overruns\":").append(r.overruns());
            sb.append(",\"maxStepUs\":").append(r.maxStepUs());
            sb.append(",\"maxSendUs\":").append(r.maxSendUs());
            sb.append(",\"active\":\"").append(JsonUtil.esc(activeNow)).append('"');
            String pendingSw = r.pendingSwitch();
            sb.append(",\"pendingSwitch\":\"").append(pendingSw == null ? "" : JsonUtil.esc(pendingSw)).append('"');
            sb.append(",\"switches\":").append(r.switches());
            sb.append(",\"switchLog\":[");
            List<String> swl = r.switchLog();
            for (int i = 0; i < swl.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append('"').append(JsonUtil.esc(swl.get(i))).append('"');
            }
            sb.append(']');
            double[] cmdNow = r.command();
            sb.append(",\"command\":[").append(cmdNow[0]).append(',').append(cmdNow[1]).append(',').append(cmdNow[2]).append(']');
            sb.append(",\"commandTimeoutMs\":").append(r.commandTimeoutMs());
            sb.append(",\"autoRecover\":").append(r.autoRecover());
            sb.append(",\"recoveries\":").append(r.recoveries());
            sb.append(",\"fallen\":").append(r.fallen());
            sb.append(",\"periodMsEff\":").append(r.effectivePeriodMs());
            sb.append(",\"periodOverrideMs\":").append(r.periodOverrideMs());
            sb.append(",\"maxSpeedDps\":").append(r.config().maxSpeedDps);
            sb.append(",\"tiltLimitDeg\":").append(String.format(java.util.Locale.US, "%.1f", Math.toDegrees(r.config().tiltLimitRad)));
            if (!run) {
                // 停下後附最近 64 步診斷（欄位見 traceCols；非有限值＝null）
                sb.append(",\"traceCols\":[");
                for (int i = 0; i < PolicyRunner.TRACE_COLS.length; i++) {
                    if (i > 0) sb.append(',');
                    sb.append('"').append(PolicyRunner.TRACE_COLS[i]).append('"');
                }
                sb.append("],\"trace\":[");
                float[][] tr = r.trace();
                for (int i = 0; i < tr.length; i++) {
                    if (i > 0) sb.append(',');
                    sb.append('[');
                    for (int j = 0; j < tr[i].length; j++) {
                        if (j > 0) sb.append(',');
                        float v = tr[i][j];
                        if (Float.isNaN(v) || Float.isInfinite(v)) sb.append("null");
                        else sb.append(String.format(java.util.Locale.US, "%.3f", v));
                    }
                    sb.append(']');
                }
                sb.append(']');
            }
            sb.append(",\"action\":").append(arr(r.lastAction()));
            sb.append(",\"servo\":").append(arr(r.lastServo()));
            sb.append(",\"endReason\":\"").append(run ? "" : JsonUtil.esc(r.endReason())).append('"');
        }
        sb.append(",\"error\":\"").append(JsonUtil.esc(lastError)).append("\"}");
        return HttpServer.ApiResponse.ok(sb.toString());
    }
}
