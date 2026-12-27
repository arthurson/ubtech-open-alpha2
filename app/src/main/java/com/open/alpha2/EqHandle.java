package com.open.alpha2;

/**
 * AudioCenter 用嘅 Equalizer 抽象：per-player framework Equalizer 同
 * session 0 global output mix EQ（{@link GlobalOutputEqualizer}）共用。
 */
interface EqHandle {
    short getNumberOfBands();
    short[] getBandLevelRange();
    void setBandLevel(short band, short level);
    short getBandLevel(short band);
    int getCenterFreq(short band);
    void setEnabled(boolean enabled);
    void release();
}

/** 包住 framework Equalizer（綁播放器 audio session；呢個 constructor 唔會出 global EQ warning）。 */
final class PlayerEq implements EqHandle {
    private final android.media.audiofx.Equalizer eq;

    PlayerEq(android.media.audiofx.Equalizer eq) {
        this.eq = eq;
    }

    @Override public short getNumberOfBands() { return eq.getNumberOfBands(); }
    @Override public short[] getBandLevelRange() { return eq.getBandLevelRange(); }
    @Override public void setBandLevel(short band, short level) { eq.setBandLevel(band, level); }
    @Override public short getBandLevel(short band) { return eq.getBandLevel(band); }
    @Override public int getCenterFreq(short band) { return eq.getCenterFreq(band); }
    @Override public void setEnabled(boolean enabled) { eq.setEnabled(enabled); }
    @Override public void release() { eq.release(); }
}
