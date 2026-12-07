package com.ubtechinc.alpha.hardware;

/**
 * 命令位姿追蹤（dead reckoning）：記下最後一次經本 App 發出的 20 軸命令值。
 *
 * <p>2026-09-06 修正舊認知：cmd 13 回包<b>不是</b>恆定的——官方 PC tuner
 * 實測回的是會變的 signed 實測值（且本 App 已改行 live 實讀）；cmd 5
 *（05 00 頭）<b>能</b>驅動本機舵機（官方 tuner ＋用戶目視確認）。舊「只有
 * cmd 3 能動、cmd13 恆定」結論疑似源於舊 00 00 發送頭，作廢。</p>
 *
 * <p>追蹤值只代表「最後一次命令」，不等於實際位置，跳舞/重啟/官方 tuner
 * 動過之後即過時——因此<b>禁止</b>用它來補齊全幀發送（曾導致 19 軸齊扯錯位
 * 的「發狂」事故）。單舵機一律走 cmd05 只動目標一個。開機到首次全量發送
 * 之前位姿未知（{@link #snapshot()} 返回 null），調用方須如實報 unknown，
 * 不可編造。</p>
 */
public final class ServoPoseTracker {
    private final int[] pose = new int[22];
    private volatile boolean known = false;
    // 2026-09-08 新增：逐軸 known 旗（servoAngleAllResponse 命令位姿榜用）。
    // 背景：全量 known 要等一次 servo/all 全發，開機後很久都未知；但單軸
    // servo/one 成功即代表那一軸肯定在命令位（±1° 誤差內），逐軸記下，
    // 使個榜儘快有東西看——依然零 wire，依然不保證其他軸（跳舞／重啟後過時）。
    private final boolean[] knownIdx = new boolean[22];

    /** 記錄一次成功的 cmd3 發送（20 軸舊全量或 22 軸全量；20 只更新前 20 軸，21/22 保持原值）。 */
    public synchronized void update(int[] angles) {
        if (angles == null || (angles.length != 20 && angles.length != 22)) return;
        System.arraycopy(angles, 0, pose, 0, angles.length);
        for (int i = 0; i < angles.length; i++) knownIdx[i] = true;
        known = true;
    }

    /** 記錄一次成功的 cmd05 單發（只 mark 那一軸 known，其餘不動）。 */
    public synchronized void updateOne(int id, int angle) {
        if (id < 1 || id > 22) return;
        pose[id - 1] = angle;
        knownIdx[id - 1] = true;
    }

    /** 當前命令位姿拷贝；未知返回 null。 */
    public synchronized int[] snapshot() {
        return known ? pose.clone() : null;
    }

    /** 逐軸版 snapshot：未知那軸回 null（servoAngleAllResponse 直接用來填榜）。 */
    public synchronized Integer[] snapshotBoxed() {
        Integer[] out = new Integer[22];
        for (int i = 0; i < 22; i++) {
            out[i] = knownIdx[i] ? Integer.valueOf(pose[i]) : null;
        }
        return out;
    }

    public synchronized boolean isKnown() {
        return known;
    }
}
