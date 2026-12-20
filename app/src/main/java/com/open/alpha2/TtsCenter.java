package com.open.alpha2;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Android 系統 TTS 層：引擎綁定、讀出、語言／引擎清單。
 */
public final class TtsCenter {
    private static final String TAG = "TtsCenter";

    /** TTS 卡選擇中的 Android 語言 BCP-47 tag (空=沿用引擎目前
     *  語言)。前端 setAndroidTtsLang() 同步寫入，對話管線 speakAndroidTts()
     *  優先用它——一選即時跟，不用等。 */
    private static final String PREF_ANDROID_TTS_LANG = "android_tts_lang";

    /** TTS 卡選擇中的具體聲音 (TextToSpeech.Voice.getName()，空=
     *  用引擎該語言預設聲)。Google TTS 每個語言有多把聲（男女／網絡／裝置），
     *  前端選完語言再選聲；這個名綁死引擎＋語言，轉引擎／轉語言時一起清
     *  （見 setTtsEngine/setTtsLang），不要將舊聲套到新語言上。 */
    private static final String PREF_ANDROID_TTS_VOICE = "android_tts_voice";

    /** TTS 跟隨 Vosk 語言包開關（語音 tab「自動跟隨 Vosk」；false＝手動＝
     *  現況不變，true＝對話 TTS／空參數 speech/tts 自動跟當前 Vosk 模型走）。
     *  prefs 持久化，預設關。開的時候手動語言／聲音選擇保留但不用（轉回手動
     *  立即還原），不必清。 */
    private static final String PREF_ANDROID_TTS_FOLLOW_VOSK = "android_tts_follow_vosk";

    /** TTS 音高／語速預設值 (TextToSpeech.setPitch/setSpeechRate，1.0＝正常)。
     *  speech/tts_prosody/set 寫入；speech/tts 無帶 pitch/rate 時用它，
     *  對話管線 speakAndroidTts() 亦用它。範圍見 ApiValidator.TTS_PROSODY_MIN/MAX。
     *  TextToSpeech 的 pitch/rate 是實例狀態，所以每次 speak 前都重設一次，
     *  不會令一次 speech/tts 的值漏落下一句。 */
    private static final String PREF_ANDROID_TTS_PITCH = "android_tts_pitch";
    private static final String PREF_ANDROID_TTS_RATE = "android_tts_rate";

    public static final int TTS_DATA_CHECK_REQUEST_CODE = 0x7454; // "T T" leetspeak-ish, 只是要一個穩定、未用過的 code

    private final Activity activity;
    private final VoskController vosk;

    public TtsCenter(Activity activity, VoskController vosk) {
        this.activity = activity;
        this.vosk = vosk;
    }

    private android.content.SharedPreferences prefs() {
        return activity.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE);
    }

    // Android system TTS (機身唯一還用得到的 TTS，直接用，不經 ISpeechInterface)。
    // 語言／聲選擇經下面 setTtsVoice() 等 endpoint 方法。
    // volatile：initAndroidTts() 在切換引擎時會從 HTTP 工作執行緒
    // 重新指派它，而每次 speech/tts 呼叫又會從其他工作執行緒讀取它——
    // 普通欄位可能讓某個執行緒看到過期／只發布一半的參照。
    private volatile TextToSpeech androidTts;
    private volatile boolean androidTtsReady = false;
    private volatile String androidTtsEnginePkg = ""; // androidTts 目前所綁定引擎的套件名稱
    /** 每次 initAndroidTts() +1；onInit callback 用來識別自己是否過期（見 initAndroidTts）。 */
    private final java.util.concurrent.atomic.AtomicInteger ttsInitGen =
            new java.util.concurrent.atomic.AtomicInteger();

    // -- 小智 AI 獨唱成首歌（self.media.sing_song → SingingCenter） --------------
    // 逐行 Android TTS：每次 speak 一個 "sing:<gen>:<index>" utteranceId，
    // UtteranceProgressListener 收到對應 onDone/onError/onStop 就放行 worker
    // 唱下一行。singingActive 俾外面（XiaozhiBridge 音訊閘、mouth LED、省電）
    // 判斷而家係咪本地獨唱進行中。全部由 singingLock 保護，worker 喺 MCP
    // tools/call 自己條背景 thread 行，唔阻 WebSocket read loop。
    public static final int SING_COMPLETED = 0;
    public static final int SING_STOPPED = 1;
    public static final int SING_ERROR = 2;
    public static final int SING_NOT_READY = 3;
    public static final int SING_BUSY = 4;
    private static final String SING_UTTERANCE_PREFIX = "sing:";
    private final Object singingLock = new Object();
    private volatile boolean singingActive = false;
    private volatile boolean singingCancelled = false;
    private volatile int singingGeneration = 0;
    private String activeSingUtteranceId;
    private LineWaiter activeSingWaiter;

    private static final class LineWaiter {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile boolean ok = false;
    }

    // listAndroidTtsLanguages() 的 legacy fallback (SVOX Pico 沒實作
    // getVoices(), IPC 層直接 throw "NullPointerException: collection ==
    // null" - 不是回空 collection, 是完全沒實作) 用的 blocking 狀態, 見
    // checkTtsDataSyncLegacy()/onTtsDataResult() javadoc。
    private final Object ttsDataCheckLock = new Object();
    private CountDownLatch ttsDataCheckLatch;
    private volatile ArrayList<String> ttsDataCheckResult;

    public boolean isReady() {
        return androidTtsReady;
    }

    /** speech/stop 等共用：停掉它 (不 shutdown，留給下次用)。 */
    public void stop() {
        stopSinging();
        TextToSpeech tts = androidTts;
        if (tts != null) {
            tts.stop();
        }
        // stop() 行 onStop 不行 onDone——這裡補關嘴燈，不靠 listener 一定到。
        LedCenter.stopMouthLedForTts();
    }

    /** onDestroy 共用：停＋shutdown。 */
    public void shutdown() {
        stopSinging();
        TextToSpeech tts = androidTts;
        if (tts != null) {
            tts.stop();
            tts.shutdown();
        }
        LedCenter.stopMouthLedForTts();
    }

    public boolean isSinging() {
        return singingActive;
    }

    /**
     * 取消進行中嘅獨唱：標記 cancelled、叫醒 worker（等待停頓／等候逐行 callback）、
     * 再 tts.stop()。worker 見旗即回 SING_STOPPED 並喺 finally 收尾（關嘴燈、
     * resume Vosk、清 singingActive）。唔會等 worker join（可能係 TTS callback
     * 執行緒／main thread 叫入嚟），所以唔可以喺呢度阻塞。
     */
    public void stopSinging() {
        LineWaiter waiter;
        synchronized (singingLock) {
            if (!singingActive && activeSingWaiter == null) return;
            singingCancelled = true;
            waiter = activeSingWaiter;
            activeSingWaiter = null;
            activeSingUtteranceId = null;
            singingLock.notifyAll();
        }
        if (waiter != null) waiter.latch.countDown();
        TextToSpeech tts = androidTts;
        if (tts != null) {
            try {
                tts.stop();
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * 本地獨唱本體：逐行 Android TTS 唱晒 {@code lines}，直到最後一行完、
     * 被 stopSinging()／stop() 打斷，或引擎出錯。同步阻塞，必須喺背景 thread
     * （例如 MCP tools/call 自己嘅 worker）呼叫。
     *
     * @return {@link #SING_COMPLETED}／{@link #SING_STOPPED}／{@link #SING_ERROR}／
     *         {@link #SING_NOT_READY}／{@link #SING_BUSY}
     */
    public int singLines(List<SingingPlan.Line> lines, Locale locale) {
        if (lines == null || lines.isEmpty()) return SING_ERROR;
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return SING_ERROR; // 低電量鎖
        TextToSpeech tts = androidTts;
        if (tts == null || !androidTtsReady) return SING_NOT_READY;
        final int gen;
        synchronized (singingLock) {
            if (singingActive) return SING_BUSY;
            singingActive = true;
            singingCancelled = false;
            singingGeneration++;
            gen = singingGeneration;
        }
        int result = SING_COMPLETED;
        boolean voskPaused = false;
        try {
            if (vosk != null) {
                try {
                    vosk.onTtsStarted();
                    voskPaused = true;
                } catch (Throwable ignore) {
                }
            }
            LedCenter.startMouthLedForTts();
            if (locale != null) {
                try {
                    int r = tts.setLanguage(locale);
                    if (r < TextToSpeech.LANG_AVAILABLE) {
                        Log.w(TAG, "singLines: locale " + locale.toLanguageTag()
                                + " not supported, sing with current language instead");
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "singLines setLanguage failed", t);
                }
            }
            for (int i = 0; i < lines.size(); i++) {
                SingingPlan.Line line = lines.get(i);
                if (line == null || line.text == null || line.text.isEmpty()) continue;
                if (!waitSingPause(line.pauseBeforeMs)) {
                    result = SING_STOPPED;
                    break;
                }
                if (isSingCancelled()) {
                    result = SING_STOPPED;
                    break;
                }
                applyProsody(tts, line.pitch, line.rate);
                final LineWaiter waiter = new LineWaiter();
                final String id = SING_UTTERANCE_PREFIX + gen + ":" + i;
                synchronized (singingLock) {
                    if (singingCancelled || singingGeneration != gen) {
                        result = SING_STOPPED;
                        break;
                    }
                    activeSingWaiter = waiter;
                    activeSingUtteranceId = id;
                }
                int rc;
                try {
                    rc = tts.speak(line.text, TextToSpeech.QUEUE_FLUSH, null, id);
                } catch (Throwable t) {
                    Log.w(TAG, "singLines speak failed at line " + i, t);
                    clearActiveSingWaiter(waiter, id);
                    result = SING_ERROR;
                    break;
                }
                if (rc != TextToSpeech.SUCCESS) {
                    Log.w(TAG, "singLines speak returned " + rc + " at line " + i);
                    clearActiveSingWaiter(waiter, id);
                    result = SING_ERROR;
                    break;
                }
                long timeoutMs = 15000L + (long) line.text.length() * 300L;
                if (timeoutMs > 120000L) timeoutMs = 120000L;
                boolean done;
                try {
                    done = waiter.latch.await(timeoutMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    done = false;
                }
                clearActiveSingWaiter(waiter, id);
                if (!done) {
                    Log.w(TAG, "singLines timed out waiting for line " + i);
                    try {
                        tts.stop();
                    } catch (Throwable ignore) {
                    }
                    result = isSingCancelled() ? SING_STOPPED : SING_ERROR;
                    break;
                }
                if (isSingCancelled()) {
                    result = SING_STOPPED;
                    break;
                }
                if (!waiter.ok) {
                    result = SING_ERROR;
                    break;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "singLines failed", t);
            result = isSingCancelled() ? SING_STOPPED : SING_ERROR;
        } finally {
            synchronized (singingLock) {
                if (singingGeneration == gen) {
                    singingActive = false;
                    activeSingWaiter = null;
                    activeSingUtteranceId = null;
                }
            }
            if (isSingCancelled()) result = SING_STOPPED;
            // 還原預設音高／語速，免最後一句嘅唱歌音高漏落下一句 speech/tts。
            try {
                applyProsody(tts, ttsPitchPref(), ttsRatePref());
            } catch (Throwable ignore) {
            }
            LedCenter.stopMouthLedForTts();
            if (voskPaused && vosk != null) {
                try {
                    vosk.onTtsFinished();
                } catch (Throwable ignore) {
                }
            }
        }
        return result;
    }

    private boolean isSingCancelled() {
        synchronized (singingLock) {
            return singingCancelled;
        }
    }

    /** 等呢句之前嘅停頓；被 stopSinging() 叫醒（cancelled）回 false。 */
    private boolean waitSingPause(long ms) {
        if (ms <= 0) return !isSingCancelled();
        long deadline = System.currentTimeMillis() + ms;
        synchronized (singingLock) {
            while (!singingCancelled) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) return true;
                try {
                    singingLock.wait(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return false;
        }
    }

    private void clearActiveSingWaiter(LineWaiter waiter, String id) {
        synchronized (singingLock) {
            if (activeSingWaiter == waiter) {
                activeSingWaiter = null;
                if (id.equals(activeSingUtteranceId)) activeSingUtteranceId = null;
            }
        }
    }

    /** UtteranceProgressListener 收到獨唱行嘅終結事件：放行 worker，唔喺度動
     * 嘴燈／Vosk／tts_end（成首歌統一由 singLines() 頭尾處理）。 */
    private void onSingUtteranceFinished(String utteranceId, boolean ok) {
        LineWaiter waiter;
        synchronized (singingLock) {
            if (activeSingUtteranceId == null || !activeSingUtteranceId.equals(utteranceId)) {
                return;
            }
            waiter = activeSingWaiter;
            activeSingWaiter = null;
            activeSingUtteranceId = null;
            if (waiter != null) waiter.ok = ok;
        }
        if (waiter != null) waiter.latch.countDown();
    }

    private static boolean isSingUtteranceId(String utteranceId) {
        return utteranceId != null && utteranceId.startsWith(SING_UTTERANCE_PREFIX);
    }

    /** 列出目前 androidTts 綁定的那個 engine 支援的所有語言/國家變體, 供
     *  speech/tts_languages endpoint 使用 (選了 engine=android 才顯示語言選擇)。
     *  getVoices() (API 21+) 做主要來源, 得到空清單才退回
     *  ACTION_CHECK_TTS_DATA legacy fallback - SVOX Pico 完全沒有實作
     *  getVoices(), IPC 層直接 throw "NullPointerException: collection ==
     *  null" (不是回傳空 collection, 已經用 try/catch 接住不會 crash, 但結果是空
     *  清單), Google TTS 則用 getVoices() 取得完整清單, 不需要走 legacy 這條路。
     *
     *  用 getVoices() 而不是 ACTION_CHECK_TTS_DATA 做主要來源的原因: 這台機器沒有
     *  Google Play Store, Google TTS 的 ACTION_CHECK_TTS_DATA 只能答出出廠
     *  內建的那一個國家變體 (中文只有 zh-TW, 英文只有 en-US) - getVoices() 直接問
     *  engine 自己完整的 voice metadata, 不受這個限制。 */
    private List<TtsLanguageOption> listAndroidTtsLanguages(Locale displayLocale) {
        List<TtsLanguageOption> viaVoices = checkTtsDataViaGetVoices(displayLocale);
        if (!viaVoices.isEmpty()) {
            return viaVoices;
        }
        // getVoices() 得到空清單 (engine 未 ready、丟出 exception 被接住、
        // 或者根本沒實作) - 不要就這樣把空清單給用戶, 退回舊方法再試一次。
        return checkTtsDataSyncLegacy(displayLocale);
    }

    /** voice 清單組裝共用：displayName 兜底＋put（getVoices／legacy 兩份逐字一樣）。 */
    private static void putLanguageOption(Map<String, TtsLanguageOption> options,
            Locale locale, String tag, Locale displayLocale) {
        String displayName = locale.getDisplayName(displayLocale);
        if (displayName == null || displayName.isEmpty() || displayName.equals(tag)) {
            displayName = tag;
        }
        options.put(tag, new TtsLanguageOption(tag, displayName));
    }

    /** voice 清單收尾共用：按 displayName 排序回傳（getVoices／legacy 兩份逐字一樣）。 */
    private static List<TtsLanguageOption> sortedOptions(Map<String, TtsLanguageOption> options) {
        List<TtsLanguageOption> result = new ArrayList<>(options.values());
        Collections.sort(result, new Comparator<TtsLanguageOption>() {
            @Override
            public int compare(TtsLanguageOption a, TtsLanguageOption b) {
                return a.displayName.compareTo(b.displayName);
            }
        });
        return result;
    }

    /** 用 TextToSpeech.getVoices() 窮舉目前 androidTts 綁定的那個 engine 支援的所有
     *  voice/語言變體 - 見 listAndroidTtsLanguages() javadoc 解釋為何選這個
     *  API 做主要來源。 */
    private List<TtsLanguageOption> checkTtsDataViaGetVoices(Locale displayLocale) {
        if (androidTts == null) {
            return new ArrayList<>();
        }
        Set<Voice> voices;
        try {
            voices = androidTts.getVoices();
        } catch (Exception e) {
            // user-confirmed 有 OEM engine 會在這裡 throw NPE/IllegalStateException
            // 而不是正常回傳 null - 當作沒有資料處理, 退回 legacy 方法。
            Log.e(TAG, "androidTts.getVoices() failed", e);
            return new ArrayList<>();
        }
        if (voices == null || voices.isEmpty()) {
            return new ArrayList<>();
        }
        Map<String, TtsLanguageOption> options = new HashMap<>();
        for (Voice voice : voices) {
            Locale locale = voice.getLocale();
            if (locale == null) continue;
            String tag = locale.toLanguageTag();
            if (tag == null || tag.isEmpty() || "und".equals(tag)) continue;
            if (options.containsKey(tag)) continue;
            putLanguageOption(options, locale, tag, displayLocale);
        }
        return sortedOptions(options);
    }

    /** 對 androidTts 目前所綁定的任何引擎發出 TextToSpeech.Engine.ACTION_CHECK_TTS_DATA，
     *  並（附逾時地）阻塞等待結果——與 Android
     *  自己「文字轉語音輸出」設定畫面建立「已安裝」清單所用的 intent 一樣。Result
     *  extras 用 lang-COUNTRY-variant 3 個字母 ISO code (例如 "eng-USA"), 不是
     *  BCP-47 - iso3ToIso1Language()/iso3ToIso1Country() 轉做 2 個字母先起
     *  Locale。 */
    private List<TtsLanguageOption> checkTtsDataSyncLegacy(Locale displayLocale) {
        String enginePkg = androidTtsEnginePkg;
        if (enginePkg == null || enginePkg.isEmpty()) {
            return new ArrayList<>();
        }
        CountDownLatch latch;
        synchronized (ttsDataCheckLock) {
            latch = new CountDownLatch(1);
            ttsDataCheckLatch = latch;
            ttsDataCheckResult = null;
        }
        try {
            Intent checkIntent = new Intent();
            checkIntent.setAction(TextToSpeech.Engine.ACTION_CHECK_TTS_DATA);
            checkIntent.setPackage(enginePkg); // 指定該 engine, 不是「隨便哪個應用程式搶到就用哪個」
            // 註：這裡多數跑在 HttpServer worker thread——startActivityForResult
            // 是 binder call，不碰 View，worker thread 調用無問題；結果經主線程
            // onActivityResult → latch 回來，不要「修正」做 mainHandler.post
            //（post 完還要等 latch，多此一舉；直接調用才不會 deadlock）。
            activity.startActivityForResult(checkIntent, TTS_DATA_CHECK_REQUEST_CODE);
        } catch (Exception e) {
            Log.e(TAG, "ACTION_CHECK_TTS_DATA launch failed for engine=" + enginePkg, e);
            return new ArrayList<>();
        }
        try {
            // 3 秒對一個正常應該即時、不涉及網路/磁碟 IO 的本機查詢來說已經很夠 - 超過
            // 還沒回應就代表有問題 (engine 沒有回應), 應該回傳空清單給 caller, 不應該
            // 令個 HTTP request 無限期卡住。
            if (!latch.await(3, TimeUnit.SECONDS)) {
                Log.e(TAG, "ACTION_CHECK_TTS_DATA timed out for engine=" + enginePkg);
                return new ArrayList<>();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return new ArrayList<>();
        }
        ArrayList<String> raw = ttsDataCheckResult;
        if (raw == null) {
            return new ArrayList<>();
        }
        Map<String, TtsLanguageOption> options = new HashMap<>();
        for (String voice : raw) {
            // "eng" 或 "eng-USA" 或 "eng-USA-FEMALE" - 拆開, 只需要 lang[-country],
            // 去除第 4 段開始的任何 variant 後綴 (不是 Locale 的 country, 也
            // 不是 toLanguageTag() 任何位置會放置的 engine-specific variant 標籤)。
            String[] parts = voice.split("-");
            if (parts.length == 0 || parts[0].isEmpty()) continue;
            // 兩段都是 ISO-639-2/ISO-3166-1 ALPHA-3 (3 個字母), 例如 "eng"/"USA" -
            // user-confirmed 實機 bug: new Locale("eng").toLanguageTag() 不會變回
            // "en" 這樣 (只有 2 個字母時才會)。Locale 的 constructor 完全不會將 3 個字母
            // 的 ISO code 轉成 2 個字母的對應版本 - 它只是把傳入的字串原樣存起來,
            // 所以 toLanguageTag() 之前會直接漏出原始的 3 字母 code ("ara",
            // "ben", "eng", ...), 而不是正確的 BCP-47 tag。iso3ToIso1Language()/
            // iso3ToIso1Country() 就是在做這個轉換, 靠 Locale.getAvailableLocales()
            // 反查, 因為 Locale 本身沒有「3 個字母轉 2 個字母」的直接 API。
            String lang2 = iso3ToIso1Language(parts[0]);
            if (lang2 == null) {
                // 不是一個有 2 個字母對應版本的 3 個字母 ISO-639-2 code -
                // user-confirmed 真實 case: "yue" (粵語) 根本沒有 ISO-639-1 2 個
                // 字母 code, 所以 iso3ToIso1Language("yue") 合理地回傳 null, 之前
                // 這裡會直接 "continue" (跳過整個 entry), 悄悄地漏掉了粵語, 雖然
                // Google TTS 確實裝了 (logcat 看到 "Download of yue-hk started"/
                // "Download yue-hk Success true")。BCP-47 (和 Java 的 Locale)
                // 都接受 3 個字母的 primary language subtag 直接使用 (IANA 的
                // language subtag registry 本身有列出 "yue" 作為合法 primary
                // subtag) - 所以退回用 3 個字母 code 原樣, 不要去掉整個語言。
                lang2 = parts[0];
            }
            String country2 = null;
            if (parts.length >= 2 && !parts[1].isEmpty()) {
                country2 = iso3ToIso1Country(parts[1]);
                if (country2 == null) {
                    // 和上面語言那句一樣的道理 - 保留原本 3 個字母 country code
                    // 比去掉好 (雖然不是 ISO-3166-1 alpha-2, 但仍然有意義)。
                    country2 = parts[1];
                }
            }
            Locale locale = (country2 != null) ? new Locale(lang2, country2) : new Locale(lang2);
            String tag = locale.toLanguageTag();
            if (options.containsKey(tag)) continue;
            putLanguageOption(options, locale, tag, displayLocale);
        }
        return sortedOptions(options);
    }

    private static volatile Map<String, String> iso3LanguageMap;
    private static volatile Map<String, String> iso3CountryMap;

    /** Lazily builds (一次性, cache 落 static field) 一個由 ISO-639-2 3 個字母語言
     *  code 到 ISO-639-1 2 個字母 code 的反查表, 因為 java.util.Locale 沒有這個方向
     *  的直接 API - 只有正向的 Locale.getISO3Language() (由一個已經是 2 個字母
     *  的 Locale 出發)。用 Locale.getAvailableLocales() (這個 JVM 支援的全部
     *  Locale) 起, 覆蓋範圍遠比手寫一個表齊全。 */
    private static String iso3ToIso1Language(String iso3) {
        Map<String, String> map = iso3LanguageMap;
        if (map == null) {
            map = new HashMap<>();
            for (Locale l : Locale.getAvailableLocales()) {
                String lang2 = l.getLanguage();
                if (lang2.isEmpty()) continue;
                try {
                    String lang3 = l.getISO3Language();
                    // 用 containsKey()+put() 而不是 putIfAbsent() - user-confirmed
                    // 真機 crash: 這部機 Android 版本早過 API 24 (Nougat),
                    // Map.putIfAbsent() 是 default method, 僅 API 24 開始才有
                    // (這個 app 自己個 minSdkVersion 是 19) - 調用下去會 throw
                    // NoSuchMethodError 令整個 app 死掉。containsKey()+put() 用
                    // pre-Java-8/pre-API-24 都支援的 Map method 做出同樣「keep the
                    // first mapping seen」的效果。
                    if (lang3 != null && !lang3.isEmpty() && !map.containsKey(lang3)) {
                        map.put(lang3, lang2);
                    }
                } catch (Exception ignored) {
                    // 有部分 Locale 會在這裡 throw MissingResourceException - 只是
                    // 代表那一個貢獻不了映射, 不是要中止建立整個表的理由。
                }
            }
            iso3LanguageMap = map;
        }
        return map.get(iso3);
    }

    /** 和 iso3ToIso1Language() 想法一樣, 但是轉 ISO-3166-1 alpha-3 國家 code
     *  (例如 "USA" -> "US")。 */
    private static String iso3ToIso1Country(String iso3) {
        Map<String, String> map = iso3CountryMap;
        if (map == null) {
            map = new HashMap<>();
            for (Locale l : Locale.getAvailableLocales()) {
                String country2 = l.getCountry();
                if (country2.isEmpty()) continue;
                try {
                    String country3 = l.getISO3Country();
                    // 見上面 iso3ToIso1Language() 為何不用 putIfAbsent()。
                    if (country3 != null && !country3.isEmpty() && !map.containsKey(country3)) {
                        map.put(country3, country2);
                    }
                } catch (Exception ignored) {
                }
            }
            iso3CountryMap = map;
        }
        return map.get(iso3);
    }

    /** langTag 傳回給 speak(text, langTag)/setLanguage(), displayName 是提供給 UI 顯示
     *  的名稱 - 在 server 端經由 Locale.getDisplayName() 建立, 不用讓前端自己維護一份
     *  tag->name 對照表。 */
    private static final class TtsLanguageOption {
        final String langTag;
        final String displayName;
        TtsLanguageOption(String langTag, String displayName) {
            this.langTag = langTag;
            this.displayName = displayName;
        }
    }

    /** speech/tts_voices 一把聲：name 是 set 時傳回來的 id (Voice.getName())，
     *  localeTag 是這把聲屬哪個語言，network＝要上網先讀到，quality＝
     *  Voice.getQuality() (API 21+ 才有 Voice，見 listAndroidTtsVoices 守門)。
     *  顯示名不在這裡砌——中／英文後綴（本地／網絡）由前端按 uiLang 加。 */
    private static final class TtsVoiceOption {
        final String name;
        final String localeTag;
        final boolean network;
        final int quality;
        TtsVoiceOption(String name, String localeTag, boolean network, int quality) {
            this.name = name;
            this.localeTag = localeTag;
            this.network = network;
            this.quality = quality;
        }
    }

    /** 列出指定語言（BCP-47 tag，空＝不過濾，整個引擎）的全部具體聲音。
     *  用 getVoices()（API 21+，這個 APK 要行 API 19，守門＋Throwable 全接，
     *  舊機回空清單不崩；與 checkTtsDataViaGetVoices 同一假設）。
     *  配對規則：locale 完全等於要求先排頭，其次與 language（zh-HK 要 zh 把聲
     *  頂上，不要返回；Google TTS 每個語言多把聲就是靠這層撈出來）。 */
    private List<TtsVoiceOption> listAndroidTtsVoices(String langTag) {
        List<TtsVoiceOption> out = new ArrayList<>();
        if (android.os.Build.VERSION.SDK_INT < 21) return out;
        TextToSpeech tts = androidTts;
        if (tts == null) return out;
        Set<Voice> voices;
        try {
            voices = tts.getVoices();
        } catch (Throwable e) {
            Log.e(TAG, "androidTts.getVoices() failed", e);
            return out;
        }
        if (voices == null || voices.isEmpty()) return out;
        Locale req = null;
        if (langTag != null && !langTag.isEmpty()) {
            try {
                req = Locale.forLanguageTag(langTag);
            } catch (Throwable ignore) {
                req = null;
            }
            if (req != null && (req.getLanguage() == null || req.getLanguage().isEmpty()
                    || "und".equals(req.getLanguage()))) {
                req = null; // 傳了個怪 tag，當無過濾比回空好
            }
        }
        List<TtsVoiceOption> exact = new ArrayList<>();
        List<TtsVoiceOption> langOnly = new ArrayList<>();
        List<TtsVoiceOption> rest = new ArrayList<>();
        for (Voice v : voices) {
            Locale locale;
            String name;
            boolean network;
            int quality;
            try {
                locale = v.getLocale();
                name = v.getName();
                network = v.isNetworkConnectionRequired();
                quality = v.getQuality();
            } catch (Throwable ignore) {
                continue;
            }
            if (locale == null || name == null || name.isEmpty()) continue;
            String tag = locale.toLanguageTag();
            if (tag == null || tag.isEmpty() || "und".equals(tag)) continue;
            TtsVoiceOption opt = new TtsVoiceOption(name, tag, network, quality);
            if (req == null) {
                rest.add(opt);
            } else if (locale.equals(req)) {
                exact.add(opt);
            } else if (locale.getLanguage().equals(req.getLanguage())) {
                langOnly.add(opt);
            }
        }
        Comparator<TtsVoiceOption> byName = new Comparator<TtsVoiceOption>() {
            @Override
            public int compare(TtsVoiceOption a, TtsVoiceOption b) {
                return a.name.compareTo(b.name);
            }
        };
        Collections.sort(exact, byName);
        Collections.sort(langOnly, byName);
        Collections.sort(rest, byName);
        // 與語言先（完全配對行先），不合語言的不回（前端選了中文不應該見到英文聲）。
        out.addAll(exact);
        out.addAll(langOnly);
        if (req == null) out.addAll(rest);
        return out;
    }

    /** 以名找聲＋setVoice。return true＝已切聲（連 locale 一起換，不用再
     *  setLanguage）；false＝找不到／不支援（caller 跌回 setLanguage 路）。 */
    private boolean applyVoiceByName(TextToSpeech tts, String voiceName) {
        if (tts == null || voiceName == null || voiceName.isEmpty()) return false;
        if (android.os.Build.VERSION.SDK_INT < 21) return false;
        try {
            Set<Voice> voices = tts.getVoices();
            if (voices == null) return false;
            for (Voice v : voices) {
                String name;
                try {
                    name = v.getName();
                } catch (Throwable ignore) {
                    continue;
                }
                if (voiceName.equals(name)) {
                    try {
                        int r = tts.setVoice(v);
                        return r == TextToSpeech.SUCCESS;
                    } catch (Throwable e) {
                        Log.w(TAG, "setVoice failed: " + voiceName, e);
                        return false;
                    }
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "applyVoiceByName getVoices failed", e);
        }
        return false;
    }

    private String ttsVoicePref() {
        try {
            String v = prefs().getString(PREF_ANDROID_TTS_VOICE, "");
            return v == null ? "" : v;
        } catch (Throwable e) {
            return "";
        }
    }

    /** 列出機身已安裝的全部 Android TTS 引擎 package name (已排序) - 供
     *  speech/tts_engines endpoint 使用, 讓 speech tab 的 Android 選項可以選擇哪個
     *  引擎發音。用一個 throwaway TextToSpeech instance 取得這個裝置層面的清單,
     *  不綁定目前使用中的 androidTts field - getEngines() 本身不是
     *  engine-specific, 不用等 androidTtsReady 才能查詢, 用 live 的
     *  androidTts 反而有可能取得「舊 engine 時捕捉到」的過時清單。 */
    private List<String> listAndroidTtsEngines() {
        List<String> result = new ArrayList<>();
        TextToSpeech probe = null;
        try {
            final CountDownLatch initLatch = new CountDownLatch(1);
            probe = new TextToSpeech(activity, status -> initLatch.countDown());
            // getEngines() 本身不需要 init 完成 (不是 engine-specific), 但稍等一下
            // 避免和 constructor 自己的 async setup 互相衝突 (部分 OEM engine 見過)。
            try {
                initLatch.await(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            List<TextToSpeech.EngineInfo> engines = probe.getEngines();
            if (engines != null) {
                Set<String> pkgs = new TreeSet<>();
                for (TextToSpeech.EngineInfo e : engines) {
                    pkgs.add(e.name);
                }
                result.addAll(pkgs);
            }
        } catch (Exception e) {
            Log.e(TAG, "androidTts.getEngines failed", e);
        } finally {
            if (probe != null) {
                probe.shutdown();
            }
        }
        return result;
    }

    /** （重新）將 androidTts 綁定到特定的 TTS 引擎，並每次都接上相同的
     * OnInitListener／UtteranceProgressListener 行為——由
     * MainActivity.onCreate() 以 enginePackage=null（裝置預設）呼叫一次，之
     * 後每當使用者切換引擎時，由 speech/set_tts_engine 再次呼叫。舊實例（若
     * 有）會先被停止並關閉，因為 Android 沒有 API 可在原地將既有的
     * TextToSpeech 重新綁定到不同引擎——切換就意味著拆掉並建構一個綁定到新引
     * 擎 Service 的全新實例。重新綁定期間，androidTtsReady 會設為 false，使
     * 在切換中途到達的 speak() 呼叫能快速失敗（見下方「speech/tts」分支），
     * 而不是悄悄交給碰巧仍被指派的任何實例。 */
    // synchronized：HTTP worker thread 同時切引擎時序列化「拆舊起新」——否則兩條 thread 讀到同一個
    // old，各自 new 一個，其中一個實例沒有人 shutdown（洩漏）；加 generation 令遲到的舊 onInit
    // callback 不可以覆蓋新一輪的 androidTtsReady／androidTtsEnginePkg。
    public synchronized void initAndroidTts(String enginePackage) {
        stopSinging();
        final int gen = ttsInitGen.incrementAndGet();
        TextToSpeech old = androidTts;
        androidTtsReady = false;
        if (old != null) {
            old.stop();
            old.shutdown();
        }
        // 使用持有者，讓 initListener 即使在 onInit() 同步觸發時（在建構子返回、
        // 「created」／androidTts 欄位被指派之前），仍能參照正在建構的實例——某些
        // OEM 引擎在失敗時確實會當場回呼，而不是一律非同步投遞。
        final TextToSpeech[] holder = new TextToSpeech[1];
        TextToSpeech.OnInitListener initListener = status -> {
            if (gen != ttsInitGen.get()) {
                // 已有更新的 initAndroidTts() 接管（這個實例已被後繼 shutdown），忽略遲到 callback。
                Log.w(TAG, "stale Android TTS init callback ignored (gen " + gen + ")");
                return;
            }
            androidTtsReady = (status == TextToSpeech.SUCCESS);
            if (androidTtsReady) {
                // 使用「被請求的」enginePackage，而不是 getDefaultEngine()——真實硬體上由
                // 使用者確認的缺陷：getDefaultEngine() 回報的是裝置全系統預設的 TTS 引擎
                // （設定層級的概念），而「不是」這個特定 TextToSpeech 實例綁定到哪個引擎。
                // 透過下方三參數建構子切換到 Pico 之後，getDefaultEngine() 仍持續回報
                // com.google.android.tts（系統預設，未變）——因此每次切換後
                // androidTtsEnginePkg 都悄悄維持錯誤，而 checkTtsDataSync() 繼續查詢「舊」
                // 引擎的語言，UI 卻顯示「新」引擎的名稱（可見於 logcat：切換到
                // com.svox.pico 之後，ACTION_CHECK_TTS_DATA 的 cmp=.../CheckVoiceData 仍
                // 指向 com.google.android.tts）。若 enginePackage 為 null（裝置預設的請
                // 求，例如 onCreate() 中的第一次初始化），則退而使用 getDefaultEngine()，
                // 因為沒有明確的請求可供信任。
                androidTtsEnginePkg = (enginePackage != null && !enginePackage.isEmpty())
                        ? enginePackage
                        : (holder[0] != null ? holder[0].getDefaultEngine() : "");
            } else {
                // status == LANG_MISSING_DATA／ERROR 通常表示此引擎在這台裝置上沒有可用
                // 的語音資料，或（若 enginePackage 無效）該套件不存在／不是 TTS 引擎——無
                // 論哪種，本應用程式都無法自行修好，除非自己附帶引擎／語音資料。
                Log.e(TAG, "Android TTS init failed, status=" + status + ", engine="
                        + (enginePackage != null ? enginePackage : "(default)"));
            }
        };
        TextToSpeech created = (enginePackage != null && !enginePackage.isEmpty())
                ? new TextToSpeech(activity, initListener, enginePackage)
                : new TextToSpeech(activity, initListener);
        holder[0] = created;
        // 不同於 onServerPlayEnd（機器人端 TTS），Android 系統 TTS 只透過這個監
        // 聽器回報逐段語音的完成，而不是透過 onInit——需要它才能知道何時停止在
        // speech/tts 的 engine=android 分支中啟動的嘴部 LED 呼吸效果。
        // 「panel_tts」是當時傳給 speak() 的 utteranceId；由於 QUEUE_FLUSH 表示
        // 本應用程式同一時間只會有一段語音在進行，onStart／onDone／onError 都會
        // 對目前進行中的任何 id 觸發。
        created.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override
            public void onStart(String utteranceId) {
                // 獨唱每行唔重複做（成首歌開始時 already vosk.onTtsStarted）。
                if (isSingUtteranceId(utteranceId)) return;
                // 獨唱期間唔理其他舊 utterance 嘅遲到 callback（唔好叫 Vosk resume／熄嘴燈）。
                if (singingActive) return;
                // 空操作：嘴部 LED 已在 speak() 被呼叫之前啟動，而不是在這裡，
                // 因此它不必等待此回呼的
                // round-trip.
                // Vosk 聆聽中就暫停回去，不要將自己的聲音再識別回去造成無限迴音。
                // mic 照樣 hold 住（pause 不放 recorder），播完 onDone 延遲 resume
                //（見 VoskController.onTtsFinished，等殘響散去先解封）。
                if (vosk != null) {
                    try {
                        vosk.onTtsStarted();
                    } catch (Throwable ignore) {
                    }
                }
            }

            @Override
            public void onDone(String utteranceId) {
                if (isSingUtteranceId(utteranceId)) {
                    onSingUtteranceFinished(utteranceId, true);
                    return;
                }
                if (singingActive) return; // 舊 utterance 遲到 callback，獨唱交返 singLines 收尾
                LedCenter.stopMouthLedForTts();
                if (vosk != null) {
                    try {
                        vosk.onTtsFinished();
                    } catch (Throwable ignore) {
                    }
                }
                // 和 robot-side TTS 的 onServerPlayEnd 一致, publish tts_end
                // 讓前端知道這句讀完了 - 小智 tab 選了本地引擎的時候靠這個 event
                // 排隊讀多句回覆 (見 xiaozhiTtsQueue 相關 comment)。isEnd 固定
                // true, Android TTS 沒有對應 onServerPlayEnd 的 isEnd 語意, 這裡
                // 沒有對應的 false case。
                EventBus.get().publish("tts_end", "{\"isEnd\":true}");
            }

            @Override
            public void onError(String utteranceId) {
                if (isSingUtteranceId(utteranceId)) {
                    onSingUtteranceFinished(utteranceId, false);
                    return;
                }
                if (singingActive) return; // 舊 utterance 遲到 callback，獨唱交返 singLines 收尾
                LedCenter.stopMouthLedForTts();
                if (vosk != null) {
                    try {
                        vosk.onTtsFinished();
                    } catch (Throwable ignore) {
                    }
                }
                // 出錯也要 publish, 不然前端的 queue 會卡在那裡等一個永遠不會來
                // 的 tts_end, 之後所有排隊的句子都讀不到。
                EventBus.get().publish("tts_end", "{\"isEnd\":true}");
            }

            @Override
            public void onStop(String utteranceId, boolean interrupted) {
                if (isSingUtteranceId(utteranceId)) {
                    onSingUtteranceFinished(utteranceId, false);
                    return;
                }
                if (singingActive) return; // 舊 utterance 遲到 stop，唔好獨唱中途熄嘴燈
                // TextToSpeech.stop() 走這裡，不經 onDone——只是關嘴燈，
                // 不 publish tts_end（不要令正在排隊的下一句自己走出來），
                // vosk resume 留回原本 stop 流程搞。無這個 override 的時候
                // speech/stop 之後個旗長期 true（嘴無限呼吸＋disco 嘴永遠讓路）。
                LedCenter.stopMouthLedForTts();
            }
        });
        androidTts = created;
    }

    /**
     * 經 Android 內置 TTS 讀一句 (供語意配對答案等不經 speech/tts
     * endpoint 的內部調用)。與 speech/tts engine=android 分支同一個語義:
     * locale 參數現在只是 fallback —— TTS 卡有明確選擇
     * (PREF_ANDROID_TTS_LANG 非空) 就優先用卡的選擇，對話 TTS 即時跟卡走；
     * 卡留空 ("沿用引擎目前語言") 先用傳入的自動判斷值。
     * 跟隨 Vosk 開的時候（見 PREF_ANDROID_TTS_FOLLOW_VOSK）：有效語言改跟
     * 當前 Vosk 模型走（引擎現有聲裡面選最對那個，經 resolveFollowLocale；
     * 舊手動聲不跟），選不到先跌回下面手動邏輯，不靜音。
     * 嘗試切 locale (不支援就記 warning 照用引擎現有語言讀, 不靜音),
     * QUEUE_FLUSH 單句播放。嘴 LED 由 UtteranceProgressListener 負責關,
     * 呼叫方開始前點亮、失敗時自己關即可。
     * @return true = 已送去播放, false = Android TTS 未 ready (呼叫方要自己關燈)
     */
    public boolean speakAndroidTts(String text, java.util.Locale locale) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return false; // 低電量鎖
        if (isSinging()) {
            Log.w(TAG, "speakAndroidTts: singing in progress, drop: " + text);
            return false;
        }
        TextToSpeech tts = androidTts;
        if (tts == null || !androidTtsReady || text == null || text.isEmpty()) {
            Log.w(TAG, "speakAndroidTts: Android TTS not ready, drop: " + text);
            return false;
        }
        // 自動跟隨 Vosk：有效語言跟當前模型走，舊手動聲不跟（聲綁死舊語言）。
        java.util.Locale followLocale = ttsFollowVosk() ? resolveFollowLocale() : null;
        // TTS 卡優先：有明確選擇就用它，否則用傳入的自動判斷值。
        // 跟隨開＋解到聲就不行這裡（上面已經有有效語言）。
        java.util.Locale effective = locale;
        if (followLocale == null) {
            try {
                String cardLang = prefs().getString(PREF_ANDROID_TTS_LANG, "");
                if (cardLang != null && !cardLang.isEmpty()) {
                    effective = java.util.Locale.forLanguageTag(cardLang);
                }
            } catch (Throwable ignore) {
            }
        } else {
            effective = followLocale;
        }
        locale = effective;
        // 卡有選具體聲就用聲（setVoice 連 locale 一起換）；跟隨開就不用聲，
        // 找不到先跌回下面 setLanguage。
        boolean voiced = false;
        if (followLocale == null) {
            try {
                voiced = applyVoiceByName(tts, ttsVoicePref());
            } catch (Throwable ignore) {
                voiced = false;
            }
        }
        if (locale != null && !voiced) {
            try {
                int r = tts.setLanguage(locale);
                if (r < TextToSpeech.LANG_AVAILABLE) {
                    Log.w(TAG, "speakAndroidTts: locale " + locale.toLanguageTag()
                            + " not supported, speak with current language instead");
                }
            } catch (Exception e) {
                Log.w(TAG, "speakAndroidTts setLanguage failed", e);
            }
        }
        applyProsody(tts, ttsPitchPref(), ttsRatePref());
        try {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "semantic_tts");
            return true;
        } catch (Exception e) {
            Log.w(TAG, "speakAndroidTts speak failed", e);
            return false;
        }
    }

    /** 接住 checkTtsDataSyncLegacy() 發出的 ACTION_CHECK_TTS_DATA 結果 (由
     *  MainActivity.onActivityResult 轉交)。只處理這個 app 自己認得的
     *  requestCode, 其他一律交回給 super。 */
    public void onTtsDataResult(android.content.Intent data) {
        CountDownLatch latch;
        synchronized (ttsDataCheckLock) {
            latch = ttsDataCheckLatch;
            ttsDataCheckResult = (data != null)
                    ? data.getStringArrayListExtra(TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES)
                    : null;
        }
        if (latch != null) {
            latch.countDown();
        }
    }

    // -- HTTP endpoints (handleApi 轉調，參數校驗照舊經 ApiValidator) ----------

    /** speech/tts engine=android 分支本體。回 null = 已送去讀；回字串 = 錯誤訊息。
     *  voice（可空）＝ Voice.getName()：有就優先 setVoice（連 locale 一起換，
     *  不要求 lang 相符）；找不到先跌回 lang 路。空就照舊只用 lang。
     *  跟隨 Vosk 開＋lang／voice 都無帶（前端自動模式個測試按鈕就是這樣送）：
     *  改跟當前 Vosk 模型解出來個聲讀；解不到就沿用引擎目前語言（不報錯）。
     *  明確帶了 lang／voice（Blockly／curl）一律優先，不受跟隨影響。
     *  pitch／rate（可 null）：null＝用 speech/tts_prosody 預設值。 */
    public String speakPanelTts(String text, String lang, String voice, Float pitch, Float rate) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return "low battery power lock"; // 低電量鎖
        if (isSinging()) return "singing in progress - wait for the song to finish or stop it first";
        if (androidTts == null || !androidTtsReady) {
            return "Android TTS not ready";
        }
        boolean voiced = false;
        if (voice != null && !voice.isEmpty()) {
            voiced = applyVoiceByName(androidTts, voice);
            if (!voiced) {
                Log.w(TAG, "speakPanelTts: voice not found, fallback to lang: " + voice);
            }
        }
        if (!voiced && !lang.isEmpty()) {
            Locale locale = Locale.forLanguageTag(lang);
            int result = androidTts.setLanguage(locale);
            if (result < TextToSpeech.LANG_AVAILABLE) {
                return "Android TTS engine does not support language: " + lang;
            }
        }
        if (!voiced && lang.isEmpty() && ttsFollowVosk()) {
            java.util.Locale auto = resolveFollowLocale();
            if (auto != null) {
                try {
                    int r = androidTts.setLanguage(auto);
                    if (r < TextToSpeech.LANG_AVAILABLE) {
                        Log.w(TAG, "speakPanelTts: follow locale " + auto.toLanguageTag()
                                + " not supported, speak with current language instead");
                    }
                } catch (Exception e) {
                    Log.w(TAG, "speakPanelTts follow setLanguage failed", e);
                }
            }
        }
        applyProsody(androidTts,
                pitch != null ? pitch : ttsPitchPref(),
                rate != null ? rate : ttsRatePref());
        LedCenter.startMouthLedForTts();
        try {
            androidTts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "panel_tts");
        } catch (Throwable t) {
            // speak 掟（engine 死／未 ready 競爭）不會行 onDone/onError，
            // 不清旗個嘴無限呼吸。上面 speakAndroidTts 有同款 guard。
            Log.w(TAG, "speakPanelTts speak failed", t);
            LedCenter.stopMouthLedForTts();
        }
        return null;
    }

    // Android TTS 語言選擇 - 僅 engine=android 用得 (Nuance/iFlytek
    // 兩個 AIDL engine 沒有語言參數選擇, lang 已經由 engine 本身固定,
    // 見 speech/tts 的 android 分支)。ui_lang ("zh"/"en") 控制的是
    // displayName 用哪種語言顯示。
    public HttpServer.ApiResponse ttsLanguages(Map<String, String> query) {
        boolean english = "en".equals(ApiValidator.optionalUiLang(query));
        List<TtsLanguageOption> langs = listAndroidTtsLanguages(
                english ? Locale.ENGLISH : Locale.TRADITIONAL_CHINESE);
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"languages\":[");
        for (int i = 0; i < langs.size(); i++) {
            if (i > 0) sb.append(',');
            TtsLanguageOption opt = langs.get(i);
            sb.append("{\"tag\":\"").append(MainActivity.jsonSafe(opt.langTag))
              .append("\",\"name\":\"").append(MainActivity.jsonSafe(opt.displayName)).append("\"}");
        }
        sb.append("]}");
        return HttpServer.ApiResponse.ok(sb.toString());
    }

    // Android TTS 引擎選擇 - 機身可能裝了不只一個系統 TTS 引擎 (例如出廠
    // 內建 + Google TTS + SVOX Pico), 這三個 endpoint 供 speech tab 選擇
    // speech/tts 的 engine=android 分支實際用哪個發音, 不涉及 Nuance/
    // iFlytek。
    public HttpServer.ApiResponse ttsEngines() {
        List<String> engines = listAndroidTtsEngines();
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"engines\":[");
        for (int i = 0; i < engines.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(MainActivity.jsonSafe(engines.get(i))).append('"');
        }
        sb.append("]}");
        return HttpServer.ApiResponse.ok(sb.toString());
    }

    public HttpServer.ApiResponse setTtsEngine(Map<String, String> query) {
        String enginePkg = ApiValidator.require(query, "engine");
        initAndroidTts(enginePkg);
        // 轉引擎＝舊聲作廢（個名綁死舊引擎），一起清，不要套到新引擎上。
        try {
            prefs().edit().putString(PREF_ANDROID_TTS_VOICE, "").apply();
        } catch (Throwable ignore) {
        }
        // 這個切換本身是 async (initAndroidTts() 拆舊起新一個
        // TextToSpeech instance, 再等 OnInitListener 才真正 ready) -
        // 這裡的 "ok" 只是說已經觸發了切換, 不代表立即可以講話, 前端
        // 應該延遲一點點先再 poll speech/cur_tts_engine。
        return HttpServer.ApiResponse.okTrue();
    }

    public HttpServer.ApiResponse curTtsEngine() {
        return HttpServer.ApiResponse.ok(
                "{\"ok\":true,\"engine\":\"" + MainActivity.jsonSafe(androidTtsEnginePkg) + "\"}");
    }

    // TTS 卡語言選擇的後端 pref (BCP-47 tag，空=沿用引擎
    // 目前語言)。前端 setAndroidTtsLang() 同步寫入；對話管線
    // speakAndroidTts() 優先讀它——一選即時跟。
    public HttpServer.ApiResponse setTtsLang(Map<String, String> query) {
        String lang = ApiValidator.optional(query, "lang", "");
        prefs().edit().putString(PREF_ANDROID_TTS_LANG, lang == null ? "" : lang).apply();
        // 轉語言＝舊聲作廢（不同語言不同聲），一起清。
        try {
            prefs().edit().putString(PREF_ANDROID_TTS_VOICE, "").apply();
        } catch (Throwable ignore) {
        }
        return HttpServer.ApiResponse.okTrue();
    }

    public HttpServer.ApiResponse curTtsLang() {
        String lang;
        try {
            lang = prefs().getString(PREF_ANDROID_TTS_LANG, "");
        } catch (Throwable e) {
            lang = "";
        }
        return HttpServer.ApiResponse.ok(
                "{\"ok\":true,\"lang\":\"" + MainActivity.jsonSafe(lang == null ? "" : lang) + "\"}");
    }

    // TTS 卡聲音選擇的後端 pref (Voice.getName()，空=用該語言
    // 預設聲)。前端選完語言再載入該語言的聲來選；對話管線 speakAndroidTts()
    // 與 speech/tts 都會用（經 applyVoiceByName，找不到跌回語言路）。
    // lang 參數（可空）：有就只回該語言的聲；空就回整個引擎（前端不用，留給診斷）。
    public HttpServer.ApiResponse ttsVoices(Map<String, String> query) {
        String lang = ApiValidator.optional(query, "lang", "");
        List<TtsVoiceOption> voices = listAndroidTtsVoices(lang == null ? "" : lang);
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"voices\":[");
        for (int i = 0; i < voices.size(); i++) {
            if (i > 0) sb.append(',');
            TtsVoiceOption v = voices.get(i);
            sb.append("{\"name\":\"").append(MainActivity.jsonSafe(v.name))
              .append("\",\"locale\":\"").append(MainActivity.jsonSafe(v.localeTag))
              .append("\",\"network\":").append(v.network)
              .append(",\"quality\":").append(v.quality).append('}');
        }
        sb.append("]}");
        return HttpServer.ApiResponse.ok(sb.toString());
    }

    public HttpServer.ApiResponse setTtsVoice(Map<String, String> query) {
        String voice = ApiValidator.optional(query, "voice", "");
        prefs().edit().putString(PREF_ANDROID_TTS_VOICE, voice == null ? "" : voice).apply();
        return HttpServer.ApiResponse.okTrue();
    }

    public HttpServer.ApiResponse curTtsVoice() {
        return HttpServer.ApiResponse.ok(
                "{\"ok\":true,\"voice\":\"" + MainActivity.jsonSafe(ttsVoicePref()) + "\"}");
    }

    // -- TTS 跟隨 Vosk 語言包（語音 tab 手動／自動選擇） --------------------------
    // 關＝手動（現況不變：卡語言／聲選擇＋傳入 locale 原樣行）；
    // 開＝自動（speakAndroidTts 有效語言跟當前 Vosk 模型走、
    // speech/tts 空參數一樣跟；明確帶 lang／voice 照樣優先）。
    // 解算讀 live 狀態（vosk.getDialogueLang＋引擎現有聲），不必在 vosk 切包
    // 當時寫任何東西——開機自動載入／下載自動載入這些不經 vosk/load 的路都一樣跟到。

    /** 跟隨開關現狀（prefs，預設關＝手動）。 */
    public boolean ttsFollowVosk() {
        try {
            return prefs().getBoolean(PREF_ANDROID_TTS_FOLLOW_VOSK, false);
        } catch (Throwable e) {
            return false;
        }
    }

    /** 當前 Vosk 模型解出來應該用哪個 TTS locale（引擎現有聲裡面選）。
     *  解不到（無 vosk／引擎無對應聲）回 null，呼叫方跌回手動邏輯，不靜音。 */
    private java.util.Locale resolveFollowLocale() {
        String vlang = null;
        try {
            if (vosk != null) vlang = vosk.getDialogueLang();
        } catch (Throwable ignore) {
        }
        String tag = bestTtsTagForVoskLang(vlang);
        if (tag == null) return null;
        try {
            return java.util.Locale.forLanguageTag(tag);
        } catch (Throwable ignore) {
            return null;
        }
    }

    /** Vosk 對話語言→偏好 TTS primary language 順序。zh 行先 cmn（vosk small-cn
     *  是普通話，不是粵語），再 zh，最後 yue（有中文聲好過無）；其餘一對一。 */
    private static String[] ttsLangPrefsFor(String vlang) {
        if ("zh".equals(vlang)) return new String[]{"cmn", "zh", "yue"};
        if ("en".equals(vlang)) return new String[]{"en"};
        if ("es".equals(vlang)) return new String[]{"es"};
        if ("fr".equals(vlang)) return new String[]{"fr"};
        if ("ja".equals(vlang)) return new String[]{"ja"};
        if ("de".equals(vlang)) return new String[]{"de"};
        if ("it".equals(vlang)) return new String[]{"it"};
        if ("pt".equals(vlang)) return new String[]{"pt"};
        if ("ko".equals(vlang)) return new String[]{"ko"};
        if ("ru".equals(vlang)) return new String[]{"ru"};
        return null;
    }

    /** 引擎現有語言裡面選最對當前 Vosk 模型那個 tag（BCP-47，連 region 保留，
     *  例如 es-ES 不是齋 es，engine 先 match 到）。選不到回 null。 */
    private String bestTtsTagForVoskLang(String vlang) {
        String[] prefs = ttsLangPrefsFor(vlang);
        if (prefs == null) return null;
        List<TtsLanguageOption> langs;
        try {
            langs = listAndroidTtsLanguages(java.util.Locale.US);
        } catch (Throwable e) {
            return null;
        }
        if (langs == null || langs.isEmpty()) return null;
        for (String p : prefs) {
            for (TtsLanguageOption o : langs) {
                String got;
                try {
                    got = java.util.Locale.forLanguageTag(o.langTag).getLanguage();
                } catch (Throwable ignore) {
                    continue;
                }
                if (p.equalsIgnoreCase(got)) return o.langTag;
            }
        }
        return null;
    }

    /** 跟隨現狀 JSON（cur＋set 成功都回這個，等前端一次 round trip refresh）。
     *  voskLang＝當前模型對話語言（無 vosk 就 null）；effectiveLang＝解到的
     *  TTS tag（未開／解不到就空字串）。 */
    public String ttsFollowStatusJson() {
        boolean enabled = ttsFollowVosk();
        String vlang = null;
        try {
            if (vosk != null) vlang = vosk.getDialogueLang();
        } catch (Throwable ignore) {
        }
        String eff = "";
        if (enabled) {
            String tag = bestTtsTagForVoskLang(vlang);
            if (tag != null) eff = tag;
        }
        return "{\"ok\":true,\"enabled\":" + enabled
                + ",\"voskLang\":" + (vlang == null ? "null"
                        : "\"" + MainActivity.jsonSafe(vlang) + "\"")
                + ",\"effectiveLang\":\"" + MainActivity.jsonSafe(eff) + "\"}";
    }

    public HttpServer.ApiResponse curTtsFollowVosk() {
        return HttpServer.ApiResponse.ok(ttsFollowStatusJson());
    }

    public HttpServer.ApiResponse setTtsFollowVosk(Map<String, String> query) {
        boolean enabled = ApiValidator.requireBoolean(query, "enabled");
        prefs().edit().putBoolean(PREF_ANDROID_TTS_FOLLOW_VOSK, enabled).apply();
        return HttpServer.ApiResponse.ok(ttsFollowStatusJson());
    }

    // -- TTS 音高／語速 (speech/tts_prosody/get|set) -----------------------------

    private float floatPref(String key) {
        try {
            float v = prefs().getFloat(key, 1.0f);
            if (Float.isNaN(v) || v < ApiValidator.TTS_PROSODY_MIN || v > ApiValidator.TTS_PROSODY_MAX) {
                return 1.0f;
            }
            return v;
        } catch (Throwable t) {
            return 1.0f;
        }
    }

    float ttsPitchPref() { return floatPref(PREF_ANDROID_TTS_PITCH); }

    float ttsRatePref() { return floatPref(PREF_ANDROID_TTS_RATE); }

    /** 每次 speak 前設定 pitch／rate；引擎不支援就記 warning 照讀，不靜音。 */
    private static void applyProsody(TextToSpeech tts, float pitch, float rate) {
        try {
            if (tts.setPitch(pitch) != TextToSpeech.SUCCESS) {
                Log.w(TAG, "setPitch failed: " + pitch);
            }
            if (tts.setSpeechRate(rate) != TextToSpeech.SUCCESS) {
                Log.w(TAG, "setSpeechRate failed: " + rate);
            }
        } catch (Throwable t) {
            Log.w(TAG, "applyProsody failed", t);
        }
    }

    private String ttsProsodyJson() {
        return "{\"ok\":true,\"pitch\":" + ttsPitchPref() + ",\"rate\":" + ttsRatePref() + "}";
    }

    public HttpServer.ApiResponse getTtsProsody() {
        return HttpServer.ApiResponse.ok(ttsProsodyJson());
    }

    /** pitch／rate 都是可選，無帶就保留舊值。 */
    public HttpServer.ApiResponse setTtsProsody(Map<String, String> query) {
        Float pitch = ApiValidator.optionalTtsProsody(query, "pitch");
        Float rate = ApiValidator.optionalTtsProsody(query, "rate");
        android.content.SharedPreferences.Editor e = prefs().edit();
        if (pitch != null) e.putFloat(PREF_ANDROID_TTS_PITCH, pitch);
        if (rate != null) e.putFloat(PREF_ANDROID_TTS_RATE, rate);
        e.apply();
        return HttpServer.ApiResponse.ok(ttsProsodyJson());
    }
}
