package com.open.alpha2;

import android.media.audiofx.AudioEffect;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.UUID;

/**
 * Session 0（global output mix）Equalizer，直接經 AudioEffect 建立，唔用
 * framework 嘅 {@code android.media.audiofx.Equalizer} constructor。
 *
 * <p>Android 4.4（API 19）起 framework Equalizer constructor 對
 * {@code audioSession == 0} 會無條件 {@code Log.w("Equalizer",
 * "WARNING: attaching an Equalizer to global output mix is deprecated!")}，
 * 但底層 AudioEffect 嘅 equalizer effect（EFFECT_TYPE_EQUALIZER）喺
 * session 0 照樣可用。呢個 class 用同一個 effect type／UUID 同 AOSP
 * Equalizer 一樣嘅 parameter 編碼（PARAM_NUM_BANDS 等，native byte order）
 * 操作 bands，所以功能同 Equalizer(0, 0) 一樣，只係唔會產生嗰個 warning。</p>
 *
 * <p>AudioEffect 呢啲 constructor／setParameter／getParameter 喺 compileSdk
 * 嘅 android.jar 係 @hide，targetSdk 22 嘅機（Android 4.4.2／5.1.1）冇
 * hidden API 攔截，所以用 reflection 呼叫。</p>
 */
final class GlobalOutputEqualizer implements EqHandle {
    // 同 AudioEffect.EFFECT_TYPE_NULL 一致（compileSdk android.jar 冇公開常數）
    private static final UUID EFFECT_TYPE_NULL =
            UUID.fromString("ec7178ec-e5e1-4432-a3f4-4657e6795210");

    // 同 Equalizer.java / frameworks/base/include/media/EffectEqualizerApi.h 一致
    private static final int PARAM_NUM_BANDS = 0;
    private static final int PARAM_LEVEL_RANGE = 1;
    private static final int PARAM_BAND_LEVEL = 2;
    private static final int PARAM_CENTER_FREQ = 3;

    private final AudioEffect effect;
    private final Method setParameterMethod;
    private final Method getParameterMethod;
    private short numBands = 0;

    GlobalOutputEqualizer() {
        AudioEffect created = null;
        try {
            Class<?> cls = AudioEffect.class;
            Constructor<?> ctor = cls.getConstructor(
                    UUID.class, UUID.class, int.class, int.class);
            created = (AudioEffect) ctor.newInstance(
                    AudioEffect.EFFECT_TYPE_EQUALIZER, EFFECT_TYPE_NULL, 0, 0);
            this.effect = created;
            this.setParameterMethod = cls.getMethod(
                    "setParameter", byte[].class, byte[].class);
            this.getParameterMethod = cls.getMethod(
                    "getParameter", byte[].class, byte[].class);
            // 同 Equalizer constructor 一樣即刻驗證 effect 真係有 num bands。
            getNumberOfBands();
        } catch (Throwable t) {
            if (created != null) {
                try { created.release(); } catch (Throwable ignored) { }
            }
            Throwable cause = t;
            if (cause instanceof InvocationTargetException
                    && cause.getCause() != null) {
                cause = cause.getCause();
            }
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new RuntimeException(cause);
        }
    }

    @Override
    public short getNumberOfBands() {
        if (numBands != 0) return numBands;
        byte[] result = new byte[2];
        checkStatus(invokeGet(intBytes(PARAM_NUM_BANDS), result));
        numBands = readShort(result, 0);
        return numBands;
    }

    @Override
    public short[] getBandLevelRange() {
        byte[] result = new byte[4];
        checkStatus(invokeGet(intBytes(PARAM_LEVEL_RANGE), result));
        return new short[] { readShort(result, 0), readShort(result, 2) };
    }

    @Override
    public void setBandLevel(short band, short level) {
        byte[] param = intBytes(PARAM_BAND_LEVEL, band);
        byte[] value = shortBytes(level);
        checkStatus(invokeSet(param, value));
    }

    @Override
    public short getBandLevel(short band) {
        byte[] result = new byte[2];
        checkStatus(invokeGet(intBytes(PARAM_BAND_LEVEL, band), result));
        return readShort(result, 0);
    }

    @Override
    public int getCenterFreq(short band) {
        byte[] result = new byte[4];
        checkStatus(invokeGet(intBytes(PARAM_CENTER_FREQ, band), result));
        return readInt(result, 0);
    }

    @Override
    public void setEnabled(boolean enabled) {
        effect.setEnabled(enabled);
    }

    @Override
    public void release() {
        effect.release();
    }

    private int invokeSet(byte[] param, byte[] value) {
        try {
            return (Integer) setParameterMethod.invoke(effect, param, value);
        } catch (InvocationTargetException e) {
            throw propagate(e);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    private int invokeGet(byte[] param, byte[] value) {
        try {
            return (Integer) getParameterMethod.invoke(effect, param, value);
        } catch (InvocationTargetException e) {
            throw propagate(e);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    private static RuntimeException propagate(InvocationTargetException e) {
        Throwable cause = e.getCause() != null ? e.getCause() : e;
        if (cause instanceof RuntimeException) return (RuntimeException) cause;
        return new RuntimeException(cause);
    }

    private static void checkStatus(int status) {
        if (status < AudioEffect.SUCCESS) {
            switch (status) {
                case AudioEffect.ERROR_BAD_VALUE:
                    throw new IllegalArgumentException("AudioEffect: bad parameter value");
                case AudioEffect.ERROR_INVALID_OPERATION:
                    throw new UnsupportedOperationException(
                            "AudioEffect: invalid parameter operation");
                default:
                    throw new RuntimeException(
                            "AudioEffect: set/get parameter error " + status);
            }
        }
    }

    private static byte[] intBytes(int... values) {
        ByteBuffer buf = ByteBuffer.allocate(values.length * 4)
                .order(ByteOrder.nativeOrder());
        for (int v : values) buf.putInt(v);
        return buf.array();
    }

    private static byte[] shortBytes(short value) {
        return ByteBuffer.allocate(2).order(ByteOrder.nativeOrder())
                .putShort(value).array();
    }

    private static short readShort(byte[] buf, int offset) {
        return ByteBuffer.wrap(buf, offset, 2).order(ByteOrder.nativeOrder()).getShort();
    }

    private static int readInt(byte[] buf, int offset) {
        return ByteBuffer.wrap(buf, offset, 4).order(ByteOrder.nativeOrder()).getInt();
    }
}
