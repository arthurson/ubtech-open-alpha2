package com.ubtechinc.alpha.hardware.policy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Policy 控制迴圈（純 Java；由 {@code UbxPlayer.startTask} 放入 play 線程執行，所以原有
 * {@code ubxPlayer.stop()} 搶佔／{@code isPlaying()} 判斷自動適用，與 {@code GaitWalker} 一樣）。
 *
 * <p>每個 period：讀重力 → 砌 obs → {@link OnnxMlp#run} → 目標 q → 速度包絡 → 送 servo。
 * Policy 輸出<b>只是目標 waypoint</b>：舵機自己在 move 時間內補間（move＝period×overlap），
 * 不是 Microduck 那種每 20ms 直接位置閉環——實機 50Hz 測試會亂震，一般運行下限 200ms，見 {@code docs/onnx-policy.md}。</p>
 *
 * <p>安全（全部在這裡，policy 輸出不可信）：
 * <ul>
 *   <li>目標 clamp 入校準範圍；非有限數值（NaN/Inf）即停（{@code bad_action}）。</li>
 *   <li>速度包絡：每格每軸變化 ≤ maxSpeedDps × move時間，防第一步由開機姿勢直接跳去 policy 目標。</li>
 *   <li>傾角連續 {@code fallConsecutive}（預設 3）格超過 {@code tiltLimitRad}（與訓練 env 的 fallen 準則
 *       40° 一致）即停（{@code fall}），舵機保持末位姿。</li>
 *   <li>重力讀數連續失效 {@code maxBadGravity} 次即停（{@code gravity_invalid}）。</li>
 *   <li>租約：超過 leaseMs 沒有 {@link #beat()} 即停（{@code lease}）；上限 maxRunMs（{@code max_run}）。</li>
 *   <li>送出連續失敗 5 次即停（{@code send_failed}）；線程被 interrupt＝硬停（{@code stopped}）。</li>
 *   <li>節拍：最近 {@code overrunWindow} 格內遲到（遲過 period/2）達 {@code overrunLimit} 格即停
 *       （{@code overrun}）——高頻（50Hz）下算或送不切，繼續跑只會令 policy 在錯的時序下控制機身。</li>
 * </ul>
 * 任何停止都是「舵機保持末位姿」，不會自動收步（與 {@code ubx/stop} 語義一致）。</p>
 *
 * <p>get-up policy（{@link Config#getup}）：由躺下站回起身。起步前（真機）要確認真是躺住在對的一面（否則 {@code not_lying}，
 * 不動舵機）；先用速度包絡擺去 ref 第 0 格（≥1 秒，與訓練 SETTLE 一致），之後 ref 不循環、播完維持末格；ref 正在播期間不查跌倒，
 * 播完後再撐 {@code hold_s} 秒先完成：有 {@code then} 就交給那個預載 policy，否則 {@code done} 停機（舵機保持站姿）。
 * 播完後仍然傾倒（傾角連續超標）照舊 {@code fall}，等於「沒有站起身」。</p>
 *
 * <p>跌倒自動起身（opt-in，{@link #enableAutoRecover}）：跌低並穩定躺住就切去對應的 get-up policy，完成後按 {@code then} 交接。</p>
 *
 * <p>多 policy 預載＋即時切換（Microduck 式 hot-swap）：runner 持有一組 {@link Slot}（已載入的 policy，
 * 各自帶自己的 {@link Config}：period／act_scale／obs 類型／ref／速度包絡），同一時間只有一個 slot 控制機身。
 * {@link #requestSwitch} 在下一格開頭生效（不打斷進行中的格）：換入新 slot 的 period／move 時間／速度包絡，
 * walk ref 由頭（起步段）開始，而 {@code prev action} 會由上一格的目標 q 換算成新 policy 的 action 單位
 * （{@link #convertPrev}），令新 policy 見到同上一個目標一致的「上一個動作」。Lease／max_run／overrun 等會話級
 * 設定沿用起步 slot。</p>
 */
public final class PolicyRunner implements Runnable {

    public interface Sender { boolean send(int[] angles20, int timeMs); }

    /** 回加速度計 [x,y,z]（m/s²，已平滑）；讀數過期／沒有 sensor 回 null。 */
    public interface AccelSource { double[] accel(); }

    /** 當前命令位姿（20 軸 servo 角度）；未知回 null。 */
    public interface PoseSource { int[] pose(); }

    /** walk 殘差 policy 用的參考動作（rl/ref/*.json 的 q，rad，每行 20）。 */
    public static final class Ref {
        final double[][] q;
        final int loopA, loopB;
        final double dtSec;                  // ref 每格時間（ref.json 的 dt，URDF 的是 0.02）
        public Ref(double[][] q, int loopA, int loopB) { this(q, loopA, loopB, 0.02); }
        public Ref(double[][] q, int loopA, int loopB, double dtSec) {
            if (q == null || q.length == 0) throw new IllegalArgumentException("empty ref");
            if (loopA < 0 || loopB <= loopA || loopB > q.length) throw new IllegalArgumentException("bad ref loop");
            for (double[] r : q) if (r.length != Alpha2PolicyIo.N) throw new IllegalArgumentException("ref row != 20");
            if (!(dtSec >= 0.001 && dtSec <= 1.0)) throw new IllegalArgumentException("bad ref dt " + dtSec);
            this.q = q; this.loopA = loopA; this.loopB = loopB; this.dtSec = dtSec;
        }
        /** 每個 policy 步 ref 前進多少格（period/dt；50Hz＋dt 0.02＝1，250ms＝12.5）。 */
        double framesPerStep(int periodMs) { return periodMs / (dtSec * 1000.0); }
        /** 位置 pos（格，可帶小數）的 ref；loop 段循環，格間線性內插。 */
        double[] at(double pos) {
            int len = loopB - loopA;
            if (pos >= loopB) pos = loopA + ((pos - loopA) % len);
            int i = (int) Math.floor(pos);
            double f = pos - i;
            if (f < 1e-9) return q[i];
            int j = i + 1 < loopB ? i + 1 : loopA;
            double[] a = q[i], b = q[j], o = new double[Alpha2PolicyIo.N];
            for (int k = 0; k < o.length; k++) o[k] = a[k] + f * (b[k] - a[k]);
            return o;
        }
        double phase(double pos) { return pos >= loopA ? 2 * Math.PI * (pos - loopA) / (loopB - loopA) : -1; }
        /** get-up 用（不循環）：位置 pos 的 ref，格間線性內插，超出末格就維持末格姿勢（與 GetUpEnv.ref_q 一致）。 */
        double[] atHold(double pos) {
            int last = q.length - 1;
            if (pos <= 0) return q[0];
            if (pos >= last) return q[last];
            int i = (int) Math.floor(pos);
            double f = pos - i;
            if (f < 1e-9) return q[i];
            double[] a = q[i], b = q[i + 1], o = new double[Alpha2PolicyIo.N];
            for (int k = 0; k < o.length; k++) o[k] = a[k] + f * (b[k] - a[k]);
            return o;
        }
        /** ref 總格數 T。 */
        public int frames() { return q.length; }
        public double dtSec() { return dtSec; }
    }

    /**
     * walk_lib 參考動作庫（rl/ref/lib.json，與 rl/alpha2_env.py WalkLibEnv 一致）：指令揀 entry，policy 喺
     * 該 entry 嘅官方動作上面加殘差。entries[0]＝stand（null：基準係零位姿勢）；entries[1..6]＝
     * fwd, back, left, right, turnl, turnr（LIB_NAMES 次序）。nominal＝每軸標稱速度（揀 entry 同 cmd_max 用）；
     * blend＝切換時由切換嗰刻嘅命令位姿混合去新 entry 嘅控制步數（LIB_BLEND）；deadband＝選動作嘅死區比例（LIB_DEADBAND）。
     */
    public static final class RefLib {
        public static final int N_ENTRIES = 7;
        public final Ref[] entries = new Ref[N_ENTRIES];
        public final double[] nominal = new double[3];
        public final double blend;
        public final double deadband;

        public RefLib(Ref[] entries, double[] nominal, double blend, double deadband) {
            if (entries == null || entries.length != N_ENTRIES) throw new IllegalArgumentException("ref lib needs " + N_ENTRIES + " entries (stand + 6 actions)");
            for (int i = 1; i < N_ENTRIES; i++) if (entries[i] == null) throw new IllegalArgumentException("ref lib entry " + i + " is missing");
            if (nominal == null || nominal.length != 3) throw new IllegalArgumentException("ref lib nominal needs 3 values");
            for (double v : nominal) if (!(v > 0) || Double.isInfinite(v)) throw new IllegalArgumentException("ref lib nominal values must be > 0");
            if (!(blend >= 1.0) || Double.isInfinite(blend)) throw new IllegalArgumentException("ref lib blend must be >= 1");
            if (!(deadband > 0.0 && deadband <= 1.0)) throw new IllegalArgumentException("ref lib deadband must be in (0,1]");
            this.entries[0] = null;
            for (int i = 1; i < N_ENTRIES; i++) this.entries[i] = entries[i];
            System.arraycopy(nominal, 0, this.nominal, 0, 3);
            this.blend = blend;
            this.deadband = deadband;
        }

        /** 指令 (vx,vy,wz) → entry：cmd/nominal 最大嘅軸決定（1 fwd, 2 back, 3 left, 4 right, 5 turnl, 6 turnr）；死區內＝0 stand。 */
        public int select(double[] cmd) {
            int bi = 0;
            double bz = 0;
            for (int i = 0; i < 3; i++) {
                double c = cmd == null || i >= cmd.length ? 0.0 : cmd[i];
                double z = c / nominal[i];
                if (Math.abs(z) > bz) { bz = Math.abs(z); bi = i; }
            }
            if (bz < deadband) return 0;
            double c = cmd[bi];
            return 1 + 2 * bi + (c > 0 ? 0 : 1);
        }
        public int size() { return N_ENTRIES; }
    }

    /** 設定（由 manifest 轉入）。 */
    public static final class Config {
        public int periodMs = 400;
        public float moveOverlap = 1.05f;
        public double actScale = 0.3;
        public int obsDim = Alpha2PolicyIo.OBS_STAND;
        public int[] axes = {1, 2, 3};
        public int[] lo, hi;                       // servo ID 1..20 校準範圍
        public double maxSpeedDps = 90.0;          // 官方步態峰值 60°/s
        public double tiltLimitRad = Math.toRadians(40);
        public int maxBadGravity = 3;
        public long leaseMs = 5000;
        public long maxRunMs = 60000;
        public boolean dry = false;                // true＝只計算不送 servo
        public int overrunWindow = 50;             // 最近多少格內計遲到
        public int overrunLimit = 10;              // 遲到格數達這個值即停（"overrun"）
        public int fallConsecutive = 3;            // 連續多少格傾角超標先當 fall（濾走單次尖峰）
        public Ref ref;                            // walk／walk_ref／get-up 用的參考動作
        public RefLib lib;                         // walk_lib 的參考動作庫（rl/ref/lib.json）
        // 統一格式（obs 68，ONNX 兩個輸出 action＋delta；target＝基準＋delta，見 Alpha2PolicyIo.obsUnified）
        public boolean unified = false;
        public boolean accelObs = false;           // obs 74：統一 obs 68 ＋ 加速度計 block（[68:71] acc、[71:74] 上一步 acc）
        public boolean zeroDefault = false;        // 預設姿勢 q_default＝零位（統一格式訓練用）；false＝官方開機姿勢（舊格式）
        public boolean settleToBase = false;       // 統一 stand／walk／walk_lib：起步前先零殘差擺去基準姿勢（開機姿勢→零位），到位先行 policy
        public String task = "";                   // stand｜walk｜walk_ref｜walk_lib｜getup_back｜getup_front
        public double gaitPeriodS = 1.0;           // stand／walk 的自由運行時鐘週期（秒）
        public double[] cmdMax = {0.05, 0.03, 0.4};   // walk 的速度指令上限
        public double getupEndFrames = 0;          // get-up「ref 完」在 ref 格數的位置（0＝ref 總格數；統一格式＝T×ctrl_dt/ref.dt）
        // get-up（由躺下站回起身；ref 不循環，obs 尾二格是 [progress, over]）
        public boolean getup = false;
        public String lying = "";                  // 要求起步時躺住的方向 "back"／"front"（真機先查；dry 不查）
        public double holdS = 3.0;                 // ref 播完後再撐幾耐先當完成
        public String then = "";                   // 完成後交給的預載 slot 名（空＝停機："done"）
    }

    /** 這個 slot 訓練用的預設姿勢 q0（obs 與 stand／walk 殘差基準都以它為準）。 */
    static double[] q0Of(Config c) { return c.zeroDefault ? Alpha2PolicyIo.qZero() : Alpha2PolicyIo.qDefault(); }

    /** get-up 起步前先慢慢擺去 ref 第 0 格（與訓練 env 的 SETTLE 一致：先在地上守 1 秒），最長等這麼久。 */
    static final long GETUP_SETTLE_MIN_MS = 1000, GETUP_SETTLE_MAX_MS = 6000;

    /** 一個已載入的 policy（名＋模型＋它自己的設定）。同一 runner 內 name 唯一。 */
    public static final class Slot {
        public final String name;
        public final OnnxMlp model;
        public final Config cfg;
        public Slot(String name, OnnxMlp model, Config cfg) {
            if (name == null || name.isEmpty() || model == null || cfg == null) throw new IllegalArgumentException("null arg");
            this.name = name; this.model = model; this.cfg = cfg;
        }
    }

    static final String DEFAULT_SLOT = "policy";
    private static final int SWITCH_LOG_N = 16;

    private final CopyOnWriteArrayList<Slot> slots = new CopyOnWriteArrayList<Slot>();
    private volatile Slot active;                  // 現在控制機身的 slot
    private volatile String pendingSwitch;         // 下一格開頭要換入的 slot 名（null＝沒有）
    private volatile int switches;                 // 已生效的切換次數
    private volatile int periodOverride;           // 決策週期覆寫（ms；0＝用各 policy 自己的 period）
    // 跌倒自動起身（opt-in）：跌低後不再行 policy／不送 servo，穩定躺住 dwell 毫秒先切去對應的 get-up slot
    private volatile String recoverBack, recoverFront;
    private volatile int recoverMax = 0;               // 每次運行最多自動起身多少次（0＝沒有啟用）
    private volatile long recoverDwellMs = 1500, recoverGiveUpMs = 10000;
    private volatile int recoveries;
    private volatile boolean fallen;
    private volatile int effPeriodMs;              // 現在實際正在用的決策週期
    /** 覆寫週期的合法範圍（ms）：下限＝chest 協議做得到的最短 move（20），上限 1000；面板／API 再收窄。 */
    public static final int OVERRIDE_MIN_MS = 20, OVERRIDE_MAX_MS = 1000;
    private final List<String> switchLog = new ArrayList<String>();   // 最近 SWITCH_LOG_N 次："step:from>to"
    private final Config cfg;                      // 會話級設定（lease／max_run／dry／overrun…），取自起步 slot
    private final Sender sender;
    private final AccelSource accel;
    private final PoseSource poseSrc;

    private volatile long lastBeatMs;
    private volatile boolean running;
    private volatile String endReason = "";
    private volatile int steps;
    private volatile double tiltDeg;
    private volatile float[] lastAction = new float[Alpha2PolicyIo.N];
    private volatile int[] lastServo = new int[Alpha2PolicyIo.N];
    private volatile long lastInferUs;
    // 診斷 trace：最近 TRACE_N 步，每步 11 欄（見 TRACE_COLS）；停下後給面板顯示／複製。
    public static final int TRACE_N = 64;
    public static final String[] TRACE_COLS = {"step", "tiltDeg", "gx", "gy", "gz", "ax", "ay", "az", "maxAct", "maxDeltaDeg", "stepMs"};
    private final float[][] trace = new float[TRACE_N][TRACE_COLS.length];
    private int traceCount = 0;
    private volatile int overruns;          // 累計遲到格數（遲過 period/2）
    private volatile long maxStepUs;        // 單格（推論＋送出）最長耗時
    private volatile long maxSendUs;        // 單次送出最長耗時

    /** 單 policy（舊 API）：等同只有一個叫 {@value #DEFAULT_SLOT} 的 slot。 */
    public PolicyRunner(OnnxMlp model, Config cfg, Sender sender, AccelSource accel, PoseSource pose) {
        this(singleSlot(model, cfg), DEFAULT_SLOT, sender, accel, pose);
    }

    private static List<Slot> singleSlot(OnnxMlp model, Config cfg) {
        if (model == null || cfg == null) throw new IllegalArgumentException("null arg");
        List<Slot> l = new ArrayList<Slot>();
        l.add(new Slot(DEFAULT_SLOT, model, cfg));
        return l;
    }

    /** 多 policy：{@code init} 是預載的 slot（名唯一），{@code activeName} 是起步那個。 */
    public PolicyRunner(List<Slot> init, String activeName, Sender sender, AccelSource accel, PoseSource pose) {
        if (init == null || init.isEmpty() || activeName == null || sender == null || accel == null || pose == null) {
            throw new IllegalArgumentException("null arg");
        }
        Slot start = null;
        for (Slot sl : init) {
            checkSlot(sl);
            for (Slot o : slots) if (o.name.equals(sl.name)) throw new IllegalArgumentException("duplicate slot " + sl.name);
            slots.add(sl);
            if (sl.name.equals(activeName)) start = sl;
        }
        if (start == null) throw new IllegalArgumentException("active slot not preloaded: " + activeName);
        this.active = start;
        this.cfg = start.cfg;
        this.effPeriodMs = start.cfg.periodMs;
        this.sender = sender; this.accel = accel; this.poseSrc = pose;
    }

    /** 每個 slot 的設定驗證（與舊單 policy 構造器一致）。 */
    private static void checkSlot(Slot sl) {
        Config cfg = sl.cfg;
        OnnxMlp model = sl.model;
        if (cfg.lo == null || cfg.hi == null || cfg.lo.length < 20 || cfg.hi.length < 20) {
            throw new IllegalArgumentException("need servo limits for 20 axes");
        }
        if (cfg.obsDim != model.inputDim()) {
            throw new IllegalArgumentException("config obs_dim " + cfg.obsDim + " != model input " + model.inputDim());
        }
        if (model.outputDim() != Alpha2PolicyIo.N) {
            throw new IllegalArgumentException("model output " + model.outputDim() + " != 20 actions");
        }
        if (cfg.obsDim == Alpha2PolicyIo.OBS_WALK && cfg.ref == null) {
            throw new IllegalArgumentException("walk policy (obs 65) needs a ref");
        }
        if (cfg.getup && !cfg.unified && cfg.obsDim != Alpha2PolicyIo.OBS_WALK) throw new IllegalArgumentException("getup policy needs obs 65");
        if (cfg.getup && !(cfg.holdS >= 0)) throw new IllegalArgumentException("hold_s < 0");
        if (cfg.unified) {
            if (cfg.obsDim != (cfg.accelObs ? Alpha2PolicyIo.OBS_UNIFIED_ACC : Alpha2PolicyIo.OBS_UNIFIED)) throw new IllegalArgumentException("unified policy needs obs " + (cfg.accelObs ? Alpha2PolicyIo.OBS_UNIFIED_ACC : Alpha2PolicyIo.OBS_UNIFIED));
            if (!model.hasOutput("action") || !model.hasOutput("delta")
                    || model.outputDim("action") != Alpha2PolicyIo.N || model.outputDim("delta") != Alpha2PolicyIo.N) {
                throw new IllegalArgumentException("unified policy needs outputs 'action' and 'delta' (20 each)");
            }
            boolean refTask = "walk_ref".equals(cfg.task) || cfg.getup;
            if (refTask && cfg.ref == null) throw new IllegalArgumentException(cfg.task + " policy needs a ref");
            if ("walk_lib".equals(cfg.task) && cfg.lib == null) throw new IllegalArgumentException("walk_lib policy needs a ref library (lib.json)");
            if ("walk_ref".equals(cfg.task) && cfg.getup) throw new IllegalArgumentException("walk_ref is not a get-up task");
            if ("walk_lib".equals(cfg.task) && cfg.getup) throw new IllegalArgumentException("walk_lib is not a get-up task");
            if (cfg.cmdMax == null || cfg.cmdMax.length != 3) throw new IllegalArgumentException("cmd_max needs 3 values");
            if (!(cfg.gaitPeriodS > 0)) throw new IllegalArgumentException("gait_period_s must be > 0");
        } else if (cfg.obsDim != Alpha2PolicyIo.OBS_STAND && cfg.obsDim != Alpha2PolicyIo.OBS_WALK) {
            throw new IllegalArgumentException("unsupported obs_dim " + cfg.obsDim + " (43 or 65; 68 = unified)");
        }
        if (cfg.periodMs < 1) throw new IllegalArgumentException("period_ms < 1");
    }

    // -- 多 policy：預載／切換 ------------------------------------------------

    private Slot find(String name) {
        for (Slot s : slots) if (s.name.equals(name)) return s;
        return null;
    }

    /** 現在控制機身的 slot 名。 */
    public String activeName() { return active.name; }
    /** 已排隊、下一格先生效的切換目標（沒有＝null）。 */
    public String pendingSwitch() { return pendingSwitch; }
    /** 已生效的切換次數。 */
    public int switches() { return switches; }
    /** 預載了的 slot 名（載入次序）。 */
    public List<String> slotNames() {
        List<String> n = new ArrayList<String>();
        for (Slot s : slots) n.add(s.name);
        return n;
    }
    /** 最近的切換記錄（舊→新），每項 "step:from>to"。 */
    public synchronized List<String> switchLog() { return new ArrayList<String>(switchLog); }

    /**
     * 要求在下一格開頭切換去已預載的 slot。回空字串＝已接受（切去現在那個＝沒有事做）；否則是拒絕原因。
     * 不會在這裡打斷進行中的格——由控制線程在格與格之間換入，所以任何線程都可以安全呼叫。
     */
    public String requestSwitch(String name) {
        if (name == null || find(name) == null) return "policy not preloaded in this run: " + name;
        if (!running) return "not running";
        pendingSwitch = name.equals(active.name) ? null : name;
        return "";
    }

    /**
     * 決策週期覆寫（ms）：套用於所有 slot，下一格開頭生效，運行前後都可以設。0＝清除（用各 policy 自己的 period）。
     * Ref 仍然按真實時間前進（每步 period/dt 格），所以只是「幾耐決定一次」變，動作軌跡的牆鐘速度不變；
     * move 時間、速度包絡（°/步）、settle 步數與遲到判定都跟新週期。回空字串＝接受，否則是原因。
     */
    public String requestPeriod(int ms) {
        if (ms != 0 && (ms < OVERRIDE_MIN_MS || ms > OVERRIDE_MAX_MS)) {
            return "period must be 0 (policy's own) or " + OVERRIDE_MIN_MS + ".." + OVERRIDE_MAX_MS + " ms";
        }
        periodOverride = ms;
        return "";
    }
    public int periodOverrideMs() { return periodOverride; }

    /**
     * 啟用「跌倒自動起身」：行（非 get-up）policy 時如果跌低（傾角連續超標）並且穩定躺住（back／front）{@code dwell} 毫秒，
     * 就切去對應的 get-up slot（{@code backSlot}／{@code frontSlot}，至少一個，要是已預載、{@code getup}、躺邊面要對）；
     * get-up 完成後照 manifest 的 {@code then} 交接。跌低期間不行 policy、不送 servo（舵機保持末位姿）。
     * 每次運行最多 {@code max} 次（get-up 後仍然傾倒都計），用完或者沒有對應 slot／躺側面／等了 giveUp 都照舊 {@code fall} 停機。
     * 起步那格就已經傾倒仍然即停（不是「跌」而是一開始就倒了）。預設不啟用——見 docs（加速度計軸映射未驗證時，
     * 誤判跌倒會在站著時啟動起身）。
     */
    public synchronized void enableAutoRecover(String backSlot, String frontSlot, int max) {
        if (max < 1) throw new IllegalArgumentException("recover max must be >= 1");
        if (backSlot == null && frontSlot == null) throw new IllegalArgumentException("auto recover needs a getup slot");
        checkRecoverSlot(backSlot, Alpha2PolicyIo.LYING_BACK);
        checkRecoverSlot(frontSlot, Alpha2PolicyIo.LYING_FRONT);
        recoverBack = backSlot; recoverFront = frontSlot; recoverMax = max;
    }

    private void checkRecoverSlot(String name, String side) {
        if (name == null) return;
        Slot sl = find(name);
        if (sl == null) throw new IllegalArgumentException("recover slot not preloaded: " + name);
        if (!sl.cfg.getup || !side.equals(sl.cfg.lying)) throw new IllegalArgumentException("slot " + name + " is not a getup_" + side + " policy");
    }

    /** 自動起身的時間參數（ms）：dwell＝穩定躺住幾耐先起身；giveUp＝跌低後等到幾耐還未能起身就停機。 */
    public void setRecoverTiming(long dwellMs, long giveUpMs) {
        if (dwellMs < 0 || giveUpMs < dwellMs) throw new IllegalArgumentException("bad recover timing");
        recoverDwellMs = dwellMs; recoverGiveUpMs = giveUpMs;
    }
    public boolean autoRecover() { return recoverMax > 0; }
    /** 已自動起身（含重試）多少次。 */
    public int recoveries() { return recoveries; }
    /** 現在是否處於「跌低等起身」狀態（不行 policy）。 */
    public boolean fallen() { return fallen; }
    /** 現在實際正在用的決策週期（ms）。 */
    public int effectivePeriodMs() { return effPeriodMs; }
    private int effPeriod(Config c) { int o = periodOverride; return o > 0 ? o : c.periodMs; }

    /** 加入（或取代同名但未被正在用的）slot；現在正在用／正在排切換的不准取代，throw IllegalStateException。 */
    public synchronized void putSlot(Slot sl) {
        checkSlot(sl);
        Slot old = find(sl.name);
        if (old != null) {
            if (old == active || sl.name.equals(pendingSwitch)) throw new IllegalStateException("slot in use: " + sl.name);
            slots.remove(old);
        }
        slots.add(sl);
    }

    /** 移除 slot；現在正在用／正在排切換的不准，throw IllegalStateException。沒有這個 slot 回 false。 */
    public synchronized boolean removeSlot(String name) {
        Slot old = find(name);
        if (old == null) return false;
        if (old == active || name.equals(pendingSwitch)) throw new IllegalStateException("slot in use: " + name);
        slots.remove(old);
        return true;
    }

    /**
     * 切換時的「上一個動作」換算：新 policy 要見到同上一個目標 q 一致的 prev action，即
     * {@code (lastTarget - newBase) / newActScale}，clip 到 [-1,1]（超出範圍＝新 policy 夠不到那個目標）。
     */
    static float[] convertPrev(double[] lastTarget, double[] newBase, double newActScale) {
        float[] p = new float[Alpha2PolicyIo.N];
        if (lastTarget == null) return p;
        for (int i = 0; i < p.length; i++) {
            double a = (lastTarget[i] - newBase[i]) / newActScale;
            if (a > 1) a = 1;
            if (a < -1) a = -1;
            p[i] = (float) a;
        }
        return p;
    }

    public void beat() { lastBeatMs = System.currentTimeMillis(); }

    /**
     * 起線程前先標記「運行中」：否則 startTask 返回後、線程真正跑起前的一刻 isRunning() 是 false，
     * 面板會以為沒有運行而不啟動心跳（租約 5 秒後過期＝「行了幾步就停」的成因之一）。
     * startTask 失敗要 {@link #cancelStart()}。
     */
    public void markStarting() { endReason = ""; lastBeatMs = System.currentTimeMillis(); running = true; }

    public void cancelStart() { running = false; }
    public boolean isRunning() { return running; }
    public String endReason() { return endReason; }
    public int steps() { return steps; }
    public double tiltDeg() { return tiltDeg; }
    public float[] lastAction() { return lastAction.clone(); }
    public int[] lastServo() { return lastServo.clone(); }
    public long lastInferUs() { return lastInferUs; }
    public int overruns() { return overruns; }

    /** 最近（最多 TRACE_N）步的診斷記錄，由舊到新；非有限值＝NaN。 */
    public synchronized float[][] trace() {
        int n = Math.min(traceCount, TRACE_N);
        float[][] out = new float[n][];
        for (int i = 0; i < n; i++) out[i] = trace[(traceCount - n + i) % TRACE_N].clone();
        return out;
    }

    private synchronized float[] traceRow() {
        float[] r = trace[traceCount % TRACE_N];
        java.util.Arrays.fill(r, Float.NaN);
        traceCount++;
        return r;
    }
    public long maxStepUs() { return maxStepUs; }
    public long maxSendUs() { return maxSendUs; }
    public Config config() { return active.cfg; }

    @Override
    public void run() {
        running = true;
        endReason = "";
        long t0 = System.currentTimeMillis();
        lastBeatMs = t0;
        try {
            endReason = loop(t0);
        } catch (InterruptedException e) {
            endReason = "stopped";
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            endReason = "error: " + e;
        } finally {
            running = false;
        }
    }

    /** policy 的殘差基準：walk＝ref 位置 pos 的 q，stand＝預設姿勢 q0。 */
    private static double[] baseOf(Config c, double pos, double[] q0) {
        if (c.getup) return c.ref.atHold(pos);
        return refLoop(c) ? c.ref.at(pos) : q0;
    }

    /** 統一 obs 的 phase 特徵（stand／walk＝自由時鐘；walk_ref＝ref 循環相位；get-up＝進度；walk_lib 另計）。 */
    private static double[] unifiedPhase(Config c, double pos, double clockS) {
        if (c.getup) {
            double end = getupEnd(c);
            return new double[] {Math.min(pos / end, 1.0), pos >= end ? 1.0 : 0.0};
        }
        if (refLoop(c)) {
            double ph = c.ref.phase(pos);                    // 未入循環窗口＝-1
            return new double[] {ph < 0 ? 0.0 : Math.sin(ph), ph < 0 ? 0.0 : Math.cos(ph)};
        }
        double ph = 2 * Math.PI * clockS / c.gaitPeriodS;
        return new double[] {Math.sin(ph), Math.cos(ph)};
    }

    /** 統一 obs：cmd 已係實際生效的速度指令（已截斷／過期歸零），base 係基準目標（walk_lib 用混合後嘅值）。 */
    private float[] unifiedObs(Config c, double[] q, float[] prev, double[] g, double[] cmd, double p0, double p1, double[] base, double[] q0, double[] acc, double[] accPrev) {
        if (c.accelObs) return Alpha2PolicyIo.obsUnified(q, prev, g, cmd, p0, p1, base, q0, acc, accPrev);
        return Alpha2PolicyIo.obsUnified(q, prev, g, cmd, p0, p1, base, q0);
    }

    /** 基準目標跟循環 ref：舊格式 walk（obs 65）／統一 walk_ref。 */
    private static boolean refLoop(Config c) {
        return c.unified ? "walk_ref".equals(c.task) : (!c.getup && c.obsDim == Alpha2PolicyIo.OBS_WALK);
    }

    /** get-up 的「ref 完」位置（ref 格）：統一格式＝T 個控制步；舊格式＝ref 總格數。 */
    private static double getupEnd(Config c) { return c.getupEndFrames > 0 ? c.getupEndFrames : c.ref.frames(); }

    // -- 速度指令（統一格式 walk）：視乎 setCommand 的時間，過了 timeout 自動歸零（防止客戶端死了還一路行）
    private volatile double[] cmdRaw = new double[3];
    private volatile long cmdAtMs = 0;
    private volatile long cmdTimeoutMs = 1500;

    /** 設定速度指令（vx m/s 向前、vy m/s 向左、wz rad/s 逆時針）；各軸按現在 policy 的 cmd_max 截斷，要持續更新（見 timeout）。
     *  統一格式 walk 同 walk_lib 都用（walk_lib 用嚟揀參考動作庫 entry）。 */
    public void setCommand(double vx, double vy, double wz) {
        if (Double.isNaN(vx) || Double.isNaN(vy) || Double.isNaN(wz)) throw new IllegalArgumentException("command is NaN");
        cmdRaw = new double[] {vx, vy, wz};
        cmdAtMs = System.currentTimeMillis();
    }
    public void setCommandTimeoutMs(long ms) {
        if (ms < 100) throw new IllegalArgumentException("command timeout < 100 ms");
        cmdTimeoutMs = ms;
    }
    public long commandTimeoutMs() { return cmdTimeoutMs; }

    /** 現在實際用的指令：只有統一格式 walk／walk_lib 用；過期歸零；按該 policy 的 cmd_max 截斷。 */
    public double[] command() { return commandFor(active.cfg); }

    private double[] commandFor(Config c) {
        double[] z = new double[3];
        if (!c.unified || !("walk".equals(c.task) || "walk_lib".equals(c.task))) return z;
        if (System.currentTimeMillis() - cmdAtMs > cmdTimeoutMs) return z;
        double[] r = cmdRaw;
        for (int i = 0; i < 3; i++) z[i] = Math.max(-c.cmdMax[i], Math.min(c.cmdMax[i], r[i]));
        return z;
    }

    private String loop(long t0) throws InterruptedException {
        int[] cur = poseSrc.pose();
        if (cur == null) return "pose_unknown";
        cur = cur.clone();
        float[] prev = new float[Alpha2PolicyIo.N];
        double[] gLast = null, accLast = null, accPrevStep = null;
        int badG = 0, sendFails = 0, t = 0, fallRun = 0;
        synchronized (this) { traceCount = 0; }
        Slot sl = active;
        Config sc = sl.cfg;                   // 現在 slot 的設定（切換時換）
        double[] q0 = q0Of(sc);               // 這個 slot 的預設姿勢（零位／開機姿勢；切換時換）
        int curP = effPeriod(sc);              // 現在的決策週期（可被覆寫，運行中可改）
        effPeriodMs = curP;
        int moveMs = Math.max(20, Math.round(curP * sc.moveOverlap));
        double maxStepDeg = sc.maxSpeedDps * moveMs / 1000.0;
        // walk：ref 隨真實時間推進（period/dt 格／步），不是固定一格——period 與 ref.dt 不同都對得上。
        double framesPerStep = sc.ref != null ? sc.ref.framesPerStep(curP) : 1.0;
        double refPos = 0.0;                  // ref 位置（格）：逐步累加，運行中改週期都不會跳
        double clockS = 0.0;                  // 統一格式 stand／walk 的自由運行時鐘（秒，真實時間）
        int ts = 0;                           // 這個 slot 裡面的步數（ref 位置用；切換時歸零）
        int libEntry = 0;                     // walk_lib：現時揀中嘅動作庫 entry（0＝stand）
        double libK0 = 0.0;                   // walk_lib：切去現時 entry 嘅控制步（ts）
        double libPos = 0.0;                  // walk_lib：現時 entry 已播嘅格數（按真實時間累加）
        double[] libFrom = null;              // walk_lib：切換時嘅命令位姿 q（混合起點；null＝q0）
        boolean settling = sc.getup || sc.settleToBase;   // get-up：先擺去 ref 第 0 格；統一 stand／walk／walk_lib：先擺去基準姿勢（不行 policy、ref／時鐘不前進）
        int settleSteps = 0;
        boolean restartSame = false;          // 自動起身重試：同一個 get-up slot 由頭再來
        String lyingNow = "";                 // 跌低等起身：現在穩正在定的躺法與開始時間
        long lyingSince = 0, fallenSince = 0;
        double[] lastTarget = null;           // 上一格 policy 的目標 q（切換時換算 prev action）
        long next = System.currentTimeMillis();
        boolean[] lateRing = new boolean[Math.max(1, cfg.overrunWindow)];
        int ringIdx = 0, lateInWindow = 0;
        while (true) {
            long s0 = System.nanoTime();
            if (Thread.interrupted()) throw new InterruptedException();
            long now = System.currentTimeMillis();
            if (now - t0 > cfg.maxRunMs) return "max_run";
            if (cfg.leaseMs > 0 && now - lastBeatMs > cfg.leaseMs) return "lease";

            // 切換：在格開頭生效（上一格的 move 已經送出，不會打斷）。
            String pend = pendingSwitch;
            if (pend != null) {
                pendingSwitch = null;
                Slot ns = find(pend);
                if (ns != null && (ns != sl || restartSame)) {
                    restartSame = false;
                    Config nc = ns.cfg;
                    double[] nq0 = q0Of(nc);
                    double[] swBase = baseOf(nc, 0, nq0);
                    if (nc.unified && "walk_lib".equals(nc.task)) {
                        // walk_lib：第一步會用而家嘅命令位姿做混合起點（揀中動作）或者 q0（stand）
                        swBase = nc.lib.select(commandFor(nc)) == 0 ? nq0 : Alpha2PolicyIo.servoToQ(cur);
                    }
                    prev = convertPrev(lastTarget, swBase, nc.actScale);
                    String from = sl.name;
                    sl = ns; sc = nc; active = ns; q0 = nq0;
                    curP = effPeriod(sc); effPeriodMs = curP;
                    moveMs = Math.max(20, Math.round(curP * sc.moveOverlap));
                    maxStepDeg = sc.maxSpeedDps * moveMs / 1000.0;
                    framesPerStep = sc.ref != null ? sc.ref.framesPerStep(curP) : 1.0;
                    ts = 0; refPos = 0.0; clockS = 0.0;
                    libEntry = 0; libK0 = 0.0; libPos = 0.0; libFrom = null;
                    settling = nc.getup || nc.settleToBase; settleSteps = 0;
                    fallRun = 0;
                    lastTarget = null;
                    next = now;                                   // period 變了：重設節拍與遲到統計
                    java.util.Arrays.fill(lateRing, false);
                    lateInWindow = 0;
                    switches++;
                    synchronized (this) {
                        if (switchLog.size() >= SWITCH_LOG_N) switchLog.remove(0);
                        switchLog.add(t + ":" + from + ">" + ns.name);
                    }
                }
            }

            // 決策週期被改（覆寫／清除）：下一格開頭生效；ref 位置是累加的，所以軌跡連續。
            int wantP = effPeriod(sc);
            if (wantP != curP) {
                curP = wantP; effPeriodMs = curP;
                moveMs = Math.max(20, Math.round(curP * sc.moveOverlap));
                maxStepDeg = sc.maxSpeedDps * moveMs / 1000.0;
                framesPerStep = sc.ref != null ? sc.ref.framesPerStep(curP) : 1.0;
                next = now;
                java.util.Arrays.fill(lateRing, false);
                lateInWindow = 0;
            }

            // get-up：ref 位置（settle 期間釘在第 0 格）；ref 播完再撐 hold_s 就完成。
            double pos = settling ? 0.0 : refPos;
            if (sc.getup && !settling) {
                double total = getupEnd(sc) + sc.holdS / sc.ref.dtSec();
                if (pos >= total) {
                    Slot nx = sc.then.isEmpty() ? null : find(sc.then);
                    if (nx != null && nx != sl) { pendingSwitch = nx.name; continue; }   // 交給 then（下一輪開頭換入）
                    return "done";
                }
            }

            double[] q = Alpha2PolicyIo.servoToQ(cur);
            double[] aRaw = accel.accel();
            double[] g = Alpha2PolicyIo.gravityBase(aRaw, sc.axes, q[18], q[19]);
            float[] row = traceRow();
            row[0] = t;
            if (aRaw != null) { row[5] = (float) aRaw[0]; row[6] = (float) aRaw[1]; row[7] = (float) aRaw[2]; }
            if (g != null) { row[2] = (float) g[0]; row[3] = (float) g[1]; row[4] = (float) g[2]; }
            if (g == null) {
                if (++badG >= cfg.maxBadGravity || gLast == null) return "gravity_invalid";
                g = gLast;
            } else {
                badG = 0;
                gLast = g;
            }
            // 加速度計 block（obs 74）：今步讀數（無效就沿用上一個）同上一步讀數；每個迴圈都更新，settle 期間都跟住行
            double[] acc = null, accPrev = null;
            if (sc.accelObs) {
                acc = Alpha2PolicyIo.accelBase(aRaw, sc.axes, q[18], q[19]);
                if (acc == null) acc = accLast != null ? accLast : g;
                accLast = acc;
                accPrev = accPrevStep != null ? accPrevStep : acc;
                accPrevStep = acc;
            }
            double tilt = Alpha2PolicyIo.tiltRad(g);
            tiltDeg = Math.toDegrees(tilt);
            row[1] = (float) tiltDeg;
            // 連續 fallConsecutive 格超標先停：單次尖峰（行路時的線加速度）不算跌。
            // 起步那格（t==0）已經超標＝開始時已經倒／歪了，不准動，即停。
            // get-up：起步已躺下，ref 正在播期間不查跌（訓練 env 都不因跌倒終止）；起步前（真機）要確認真是躺住在對的一面。
            boolean guRun = sc.getup && pos < getupEnd(sc);
            if (sc.getup && ts == 0 && settleSteps == 0 && !cfg.dry && !sc.lying.equals(Alpha2PolicyIo.lyingKind(g))) return "not_lying";
            if (guRun) {
                fallRun = 0;
            } else if (tilt > sc.tiltLimitRad) {
                if (t == 0) return "fall";
                if (++fallRun >= cfg.fallConsecutive && !fallen) {
                    if (recoverMax <= 0 || recoveries >= recoverMax) return "fall";
                    fallen = true; fallenSince = System.currentTimeMillis(); lyingNow = ""; lyingSince = 0;
                }
            } else {
                fallRun = 0;
                fallen = false;                    // 自己站回起身／被人扶正：恢復行 policy
            }
            if (fallen) {
                // 跌低等起身：不行 policy、不送 servo；穩定躺住（back／front）dwell 毫秒先切去對應 get-up slot。
                long fn = System.currentTimeMillis();
                String ly = Alpha2PolicyIo.lyingKind(g);
                if (ly.isEmpty()) { lyingNow = ""; lyingSince = 0; }
                else if (!ly.equals(lyingNow)) { lyingNow = ly; lyingSince = fn; }
                else if (fn - lyingSince >= recoverDwellMs) {
                    String target = Alpha2PolicyIo.LYING_BACK.equals(ly) ? recoverBack : recoverFront;
                    if (target == null || find(target) == null || recoveries >= recoverMax) return "fall";
                    recoveries++;
                    fallen = false; fallRun = 0;
                    restartSame = target.equals(sl.name);
                    pendingSwitch = target;
                    next = fn;
                    continue;                      // 下一輪開頭換入（與手動 switch 同一條路）
                }
                if (fn - fallenSince >= recoverGiveUpMs) return "fall";
                t++; steps = t;
                next += curP;
                long w = next - System.currentTimeMillis();
                if (w > 0) Thread.sleep(w); else next = System.currentTimeMillis();
                continue;
            }

            double[] cmdIn = commandFor(sc);
            double[] base;
            double ph0, ph1;
            if (sc.unified && "walk_lib".equals(sc.task)) {
                if (settling) {                               // settle：零殘差擺去零位姿勢
                    base = q0; ph0 = 0.0; ph1 = 0.0;
                } else {
                    // 指令揀動作（rl/alpha2_env.py WalkLibEnv._select）：換 entry 就由而家嘅命令位姿混合去新 entry 第 0 格
                    int e = sc.lib.select(cmdIn);
                    if (e != libEntry) { libEntry = e; libK0 = ts; libFrom = q.clone(); libPos = 0.0; }
                    double[] rb = libEntry == 0 ? q0 : sc.lib.entries[libEntry].at(libPos);
                    double[] bf = libFrom != null ? libFrom : q0;
                    double w = Math.min(1.0, (ts - libK0) / sc.lib.blend);
                    base = new double[Alpha2PolicyIo.N];
                    for (int i = 0; i < base.length; i++) base[i] = bf[i] * (1 - w) + rb[i] * w;
                    if (libEntry == 0) { ph0 = 0.0; ph1 = 0.0; }
                    else {
                        double ph = sc.lib.entries[libEntry].phase(libPos);
                        ph0 = ph < 0 ? 0.0 : Math.sin(ph);
                        ph1 = ph < 0 ? 0.0 : Math.cos(ph);
                    }
                }
            } else {
                base = baseOf(sc, pos, q0);
                if (sc.unified) {
                    double[] ph = unifiedPhase(sc, pos, clockS);
                    ph0 = ph[0]; ph1 = ph[1];
                } else { ph0 = 0.0; ph1 = 0.0; }
            }
            float[] obs = sc.unified
                    ? unifiedObs(sc, q, prev, g, cmdIn, ph0, ph1, base, q0, acc, accPrev)
                    : sc.getup
                    ? Alpha2PolicyIo.obsGetUp(q, prev, g, sc.ref.atHold(pos), pos / getupEnd(sc), pos >= getupEnd(sc))
                    : sc.obsDim == Alpha2PolicyIo.OBS_WALK
                    ? Alpha2PolicyIo.obsWalk(q, prev, g, sc.ref.at(pos), sc.ref.phase(pos))
                    : Alpha2PolicyIo.obsStand(q, prev, g);
            long i0 = System.nanoTime();
            float[] act, delta = null;
            if (settling) {                                   // settle＝零殘差，直接守 ref[0]
                act = new float[Alpha2PolicyIo.N];
                if (sc.unified) delta = new float[Alpha2PolicyIo.N];
            } else if (sc.unified) {
                Map<String, float[]> outs = sl.model.runAll(obs);
                act = outs.get("action");
                delta = outs.get("delta");
                for (float d : delta) if (Float.isNaN(d) || Float.isInfinite(d)) return "bad_action";
            } else {
                act = sl.model.run(obs);
            }
            lastInferUs = (System.nanoTime() - i0) / 1000;
            for (int i = 0; i < act.length; i++) {
                if (Float.isNaN(act[i]) || Float.isInfinite(act[i])) return "bad_action";
                if (act[i] > 1f) act[i] = 1f;
                if (act[i] < -1f) act[i] = -1f;
            }
            float maxAct = 0f;
            for (float x : act) maxAct = Math.max(maxAct, Math.abs(x));
            row[8] = maxAct;
            double[] tq = sc.unified ? Alpha2PolicyIo.targetQDelta(base, delta) : Alpha2PolicyIo.targetQ(base, act, sc.actScale);
            lastTarget = tq;
            int[] want = Alpha2PolicyIo.qToServo(tq, sc.lo, sc.hi);
            int[] cmd = new int[Alpha2PolicyIo.N];
            for (int i = 0; i < cmd.length; i++) {
                long d = want[i] - cur[i];
                long lim = (long) Math.floor(maxStepDeg);
                if (d > lim) d = lim;
                if (d < -lim) d = -lim;
                cmd[i] = (int) (cur[i] + d);
            }
            int md = 0;
            for (int i = 0; i < cmd.length; i++) md = Math.max(md, Math.abs(cmd[i] - cur[i]));
            row[9] = md;
            lastAction = act;
            lastServo = cmd.clone();
            if (!cfg.dry) {
                long d0 = System.nanoTime();
                boolean okSend = sender.send(cmd, moveMs);
                long dus = (System.nanoTime() - d0) / 1000;
                if (dus > maxSendUs) maxSendUs = dus;
                if (okSend) {
                    sendFails = 0;
                } else if (++sendFails >= 5) {
                    return "send_failed";
                } else {
                    // 送失敗：命令位姿 cur／prev／t 不推進（否則 obs 與真機漸行漸遠），
                    // 照拍 pacing 後下一輪重試（與 fallen 分支一樣 continue）。
                    next += curP;
                    long retryWait = next - System.currentTimeMillis();
                    if (retryWait > 0) Thread.sleep(retryWait); else next = System.currentTimeMillis();
                    continue;
                }
            }
            // dry＝rehearsal：假設舵機照命使得位，令 obs 繼續推進；真送出就用命令位姿（dead reckoning）。
            cur = cmd;
            prev = act;
            t++;
            if (settling) {
                settleSteps++;
                long ms = (long) settleSteps * curP;
                boolean reached = true;
                for (int i = 0; i < cmd.length; i++) if (Math.abs(cmd[i] - want[i]) > 1) reached = false;
                // get-up 要先在地上守夠 1 s；stand／walk／walk_lib 到位後再守一格（舵機行完 move）就起步。
                long minMs = sc.getup ? GETUP_SETTLE_MIN_MS : 2L * curP;
                if ((ms >= minMs && reached) || ms >= GETUP_SETTLE_MAX_MS) settling = false;
            } else {
                ts++;
                refPos += framesPerStep;
                clockS += curP / 1000.0;
                if (sc.unified && "walk_lib".equals(sc.task) && libEntry != 0) {
                    libPos += sc.lib.entries[libEntry].framesPerStep(curP);
                }
            }
            steps = t;

            long stepUs = (System.nanoTime() - s0) / 1000;
            row[10] = stepUs / 1000f;
            if (stepUs > maxStepUs) maxStepUs = stepUs;

            next += curP;
            long wait = next - System.currentTimeMillis();
            // 遲到＝比預定時間晚過半個 period（高頻下代表算／送不切）；視窗內太多即停。
            boolean late = wait < -(curP / 2);
            if (lateRing[ringIdx]) lateInWindow--;
            lateRing[ringIdx] = late;
            if (late) { lateInWindow++; overruns++; }
            ringIdx = (ringIdx + 1) % lateRing.length;
            if (lateInWindow >= cfg.overrunLimit) return "overrun";
            if (wait > 0) Thread.sleep(wait);
            else next = System.currentTimeMillis();          // 遲了不追拍（避免連發兩格）
        }
    }
}
