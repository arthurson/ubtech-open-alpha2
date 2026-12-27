package com.open.alpha2;

import android.content.Context;
import android.media.MediaPlayer;

import com.ubtechinc.alpha.hardware.MediaPlayerCompat;

/**
 * MediaPlayer 共用建立／收尾形（app 側入口）。
 *
 * <p>實際嘅反射相容邏輯收斂喺 sdk-module 嘅
 * {@link com.ubtechinc.alpha.hardware.MediaPlayerCompat}，咁 app 同 UbxPlayer
 * （hardware-direct 模組內）都行同一套：
 * <ul>
 *   <li>建立：預先掛好隱藏 SubtitleController 佔位，避免 AOSP 5.1.1 喺
 *       prepare/prepareAsync 完成時 scanInternalSubtitleTracks() 打
 *       E "Should have subtitle controller already set"。</li>
 *   <li>收尾：直接 release()（任何狀態合法，包括 PREPARING），唔先 stop()，
 *       並喺 release 前後清走該 player 自己 EventHandler 未處理嘅訊息，避免
 *       E "stop called in state 4"／error (-38, 0) 同 W
 *       "mediaplayer went away with unhandled events"。</li>
 * </ul>
 * 反射失敗照返回正常 player，唔影響播放功能。
 */
public final class MediaPlayerUtil {
    private MediaPlayerUtil() {}

    /** 建立一般 per-player MediaPlayer，並預先掛好 subtitle controller。 */
    public static MediaPlayer create(Context context) {
        return MediaPlayerCompat.create(context);
    }

    /** release() 並清走該 player 未處理嘅 framework callback 訊息（可傳 null）。 */
    public static void release(MediaPlayer p) {
        MediaPlayerCompat.release(p);
    }
}
