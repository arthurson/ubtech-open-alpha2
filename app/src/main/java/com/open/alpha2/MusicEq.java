package com.open.alpha2;

/**
 * 音樂 EQ 純算法／查表（零依賴：只用 java.*，不碰 android.*）。
 *
 * 與 ColorTrackLogic 一樣獨立一檔：AudioCenter 拖住整個播歌 closure，
 * `scripts/test-apivalidator.py` 純 javac runner 編不到；這檔 MusicEqTest 直接測。
 *
 * Preset 表是 5-band 參考（常見 60/230/910/3600/14000Hz，dB 整數）：
 * 值是通用樂感經驗值（不是量度標準），部機 band 數不是 5 就線性 resample。
 */
public final class MusicEq {
    private MusicEq() {}

    public static final String NORMAL = "normal";
    public static final String CLASSICAL = "classical";
    public static final String DANCE = "dance";
    public static final String ROCK = "rock";
    public static final String JAZZ = "jazz";
    public static final String POP = "pop";
    public static final String BASS = "bass";
    public static final String TREBLE = "treble";
    public static final String CUSTOM = "custom";

    public static String[] presetNames() {
        return new String[] { NORMAL, CLASSICAL, DANCE, ROCK, JAZZ, POP, BASS, TREBLE, CUSTOM };
    }

    public static boolean isPreset(String name) {
        if (name == null) return false;
        for (String p : presetNames()) {
            if (p.equals(name)) return true;
        }
        return false;
    }

    /** Preset dB 表（5-band；custom 無表，回 null——使用者存的 levels）。 */
    public static int[] presetDb(String name) {
        if (name == null) return null;
        if (name.equals(NORMAL)) return new int[] { 0, 0, 0, 0, 0 };
        if (name.equals(CLASSICAL)) return new int[] { 4, 3, -1, 3, 5 };
        if (name.equals(DANCE)) return new int[] { 5, 3, 0, 1, 4 };
        if (name.equals(ROCK)) return new int[] { 5, 3, -2, 3, 5 };
        if (name.equals(JAZZ)) return new int[] { 3, 2, 1, 3, 4 };
        if (name.equals(POP)) return new int[] { -1, 2, 4, 2, -1 };
        if (name.equals(BASS)) return new int[] { 6, 5, 2, 0, 0 };
        if (name.equals(TREBLE)) return new int[] { 0, 0, 2, 5, 6 };
        return null;
    }

    /**
     * dB 表 resample 到目標 band 數（線性插值＋四捨五入；與數即 clone）。
     * 部機不是 5-band（如 3／6／7）照播到，不必為了 EQ 寫死 band 數。
     */
    public static int[] resampleDb(int[] srcDb, int nBands) {
        if (srcDb == null || srcDb.length == 0 || nBands <= 0) return null;
        if (nBands == 1) {
            int sum = 0;
            for (int v : srcDb) sum += v;
            return new int[] { Math.round((float) sum / srcDb.length) };
        }
        if (srcDb.length == nBands) return srcDb.clone();
        int[] out = new int[nBands];
        for (int i = 0; i < nBands; i++) {
            float pos = (float) i * (srcDb.length - 1) / (nBands - 1);
            int lo = (int) pos;
            int hi = Math.min(srcDb.length - 1, lo + 1);
            float frac = pos - lo;
            out[i] = Math.round(srcDb[lo] * (1f - frac) + srcDb[hi] * frac);
        }
        return out;
    }

    /**
     * 解析前端 levels 參數（逗號分隔 mB 整數，如 "0,300,-200,100,0"）。
     * 不對即拋 IllegalArgumentException（handleApi 照收，與 zoom 那些一致）。
     */
    public static int[] parseLevelsMb(String csv, int minCount, int maxCount) {
        if (csv == null || csv.trim().isEmpty()) {
            throw new IllegalArgumentException("parameter 'levels' must be comma-separated integers");
        }
        String[] parts = csv.trim().split(",");
        if (parts.length < minCount || parts.length > maxCount) {
            throw new IllegalArgumentException("parameter 'levels' must have " + minCount
                    + "-" + maxCount + " values, got: " + parts.length);
        }
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("parameter 'levels' must be comma-separated integers, got: " + csv);
            }
        }
        return out;
    }

    public static int clampMb(int v, int lo, int hi) {
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }

    /**
     * EQ 頻響近似：喺 log 頻率軸上線性插值各 band 嘅 dB，範圍外夾住邊緣 band。
     * freqHz 要由低至高；長度不符／空即回 0 dB（唔改動頻譜）。
     * 只係畫頻譜用嘅近似，唔係真 biquad 響應。
     */
    public static double interpDb(double[] freqHz, double[] db, double f) {
        if (freqHz == null || db == null || freqHz.length == 0 || freqHz.length != db.length) return 0.0;
        int n = freqHz.length;
        if (n == 1 || f <= freqHz[0]) return db[0];
        if (f >= freqHz[n - 1]) return db[n - 1];
        for (int i = 0; i < n - 1; i++) {
            if (f <= freqHz[i + 1]) {
                double lo = Math.log(freqHz[i]);
                double hi = Math.log(freqHz[i + 1]);
                if (hi <= lo) return db[i + 1];
                double t = (Math.log(f) - lo) / (hi - lo);
                return db[i] * (1.0 - t) + db[i + 1] * t;
            }
        }
        return db[n - 1];
    }

    /** dB → 振幅倍數（20·log10）。 */
    public static double dbToAmp(double db) { return Math.pow(10.0, db / 20.0); }

    /** dB 整數 ↔ mB（前端推桿行 dB，後端 effect 行 mB）。 */
    public static int dbToMb(int db) { return db * 100; }
}
