package com.open.alpha2;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 歌詞 → 「獨唱成首歌」編排（純 java.*，唔碰 Android）。
 *
 * 小智 AI 嘅歌詞工具（lrclib）會回 plainLyrics（純文字）同 syncedLyrics（LRC
 * 時間標籤）。呢度將佢哋整理成一行一行可以交畀 Android TTS 逐句唱嘅
 * {@link Line}：去掉 metadata／版權行／純標點行、拆長句、保留段落停頓，再
 * 為每句配一個固定而有限度起伏嘅音高／語速（五聲音階式上下行），令 TTS
 * 唔係死板讀書，而係有唱歌感。時間標籤只用嚟判斷停頓／換段，唔會跟足原曲
 * 十幾秒嘅前奏間奏空等（呢個係無伴奏清唱，唔係跟伴奏）。
 *
 * 全部邏輯 deterministic（同一份歌詞 + 同一個 seed 出同一份編排），方便單元測試
 * 同重播。
 */
public final class SingingPlan {
    /** 一首歌最多唱幾行（防止異常歌詞檔／API 回覆拖死幾個鐘）。 */
    public static final int MAX_LINES = 200;
    /** 全首歌最多幾個字（同上；正常歌詞通常 300–2500 字）。 */
    public static final int MAX_CHARS = 8000;
    /** 單行太長就按標點切開（Android TTS 單句太長會斷氣／拖太久）。 */
    public static final int MAX_LINE_CHARS = 120;

    private static final int PAUSE_FIRST_MS = 0;
    private static final int PAUSE_LINE_MS = 110;
    private static final int PAUSE_STANZA_MS = 420;
    private static final int PAUSE_SECTION_MS = 650;
    private static final int PAUSE_SPLIT_MS = 70;

    // 五聲音階式音高起伏（相對 Android TTS 正常 pitch=1.0）；上行再回落。
    private static final float[] PITCH_NOTES = {
            0.94f, 1.00f, 1.06f, 1.12f, 1.18f, 1.12f, 1.06f, 1.00f
    };
    // 唱得比朗讀慢少少，長短句交替。
    private static final float[] RATE_PATTERN = {0.90f, 0.94f, 0.88f, 0.92f};
    // 避免被 Android TTS / MusicEq 嘅合法範圍邊界影響。
    private static final float MIN_PROSODY = 0.5f;
    private static final float MAX_PROSODY = 2.0f;

    /** LRC 時間標籤：[mm:ss]、[mm:ss.xx]、[mm:ss:xx]。 */
    private static final Pattern LRC_TIME_TAG =
            Pattern.compile("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?\\]");
    /** 增強 LRC 嘅逐字時間標籤：<mm:ss.xx>，只會阻住朗讀，要剝走。 */
    private static final Pattern LRC_WORD_TAG =
            Pattern.compile("<\\d{1,3}:\\d{2}(?:[.:]\\d{1,3})?>");
    /** 成行只係 [Verse 1]、(Chorus)、【間奏】 呢類段落標籤 → 唔好唱出嚟。 */
    private static final Pattern SECTION_ONLY =
            Pattern.compile("^\\s*(?:\\[[^\\]]*\\]|\\([^)]*\\)|【[^】]*】)\\s*$");
    /** 作詞／作曲／編曲／製作人等 credits 行 → 唔好唱。 */
    private static final Pattern CREDIT_LINE = Pattern.compile(
            "(?i)^\\s*(?:作[詞词]|作曲|編曲|编曲|監[製制]|监[製制]|製作人|制作人|混音|母帶|母带|"
                    + "lyrics\\s+by|written\\s+by|composed\\s+by|arranged\\s+by|"
                    + "produced\\s+by|music\\s+by)\\s*[:：]");

    /** 常用繁體字（唔同簡體寫法）；用嚟揀 zh-TW 定 zh 語音。 */
    private static final String TRADITIONAL_HINTS =
            "這個們說愛為來時會後過讓對開關聲聽見覺歡樂夢願誰還嗎裡麼與從無數風雲長門問間"
                    + "陽淚傷溫柔話語請雙隻邊遠進運選達遊電頭題顏類飯飲飽館馬驗體髮鬥魚鳥麗黃點"
                    + "齊齡龍灣萬專業兩嚴豐臨舉義習鄉書買賣車東閉聞陰陣陳雜雞離難";

    /** 一行歌詞：TTS 要唱嘅文字 + 呢句之前等幾耐 + 音高／語速。 */
    public static final class Line {
        public final String text;
        public final long pauseBeforeMs;
        public final float pitch;
        public final float rate;

        Line(String text, long pauseBeforeMs, float pitch, float rate) {
            this.text = text;
            this.pauseBeforeMs = pauseBeforeMs;
            this.pitch = pitch;
            this.rate = rate;
        }
    }

    private final List<Line> lines;
    private final String languageTag;

    private SingingPlan(List<Line> lines) {
        this.lines = Collections.unmodifiableList(lines);
        this.languageTag = detectLanguageTag(collectText(lines));
    }

    private static String collectText(List<Line> lines) {
        StringBuilder sb = new StringBuilder();
        for (Line l : lines) sb.append(l.text).append('\n');
        return sb.toString();
    }

    /** 依序要唱嘅行（unmodifiable）。 */
    public List<Line> lines() {
        return lines;
    }

    public int size() {
        return lines.size();
    }

    public boolean isEmpty() {
        return lines.isEmpty();
    }

    /** 歌詞語言 tag：zh（簡體中文）／zh-TW（繁體中文）／ja／ko／ru／en。 */
    public String languageTag() {
        return languageTag;
    }

    private static final class RawLine {
        final String text;
        final long startMs; // < 0 = plain lyrics（冇時間）
        final long pauseBeforeMs;

        RawLine(String text, long startMs, long pauseBeforeMs) {
            this.text = text;
            this.startMs = startMs;
            this.pauseBeforeMs = pauseBeforeMs;
        }
    }

    /**
     * 由歌詞文字砌編排。兩份都空／只有 metadata 就回空 plan（size()==0）。
     *
     * @param plainLyrics  純文字歌詞（可空）
     * @param syncedLyrics LRC 同步歌詞（可空；有就優先，時間標籤決定停頓）
     */
    public static SingingPlan fromLyrics(String plainLyrics, String syncedLyrics) {
        return fromLyrics(plainLyrics, syncedLyrics, "");
    }

    /** 同上，seed 用嚟令唔同歌嘅音高起點有少少唔同（例如傳 "歌名|歌手"）。 */
    public static SingingPlan fromLyrics(String plainLyrics, String syncedLyrics, String seed) {
        List<RawLine> timed = parseTimed(syncedLyrics);
        List<RawLine> plain = parsePlain(plainLyrics);
        List<RawLine> chosen;
        if (!timed.isEmpty()) {
            // LRC 通常最完整；但若 synced 明顯得幾句（殘缺），plain 齊全就用 plain。
            if (plain.isEmpty() || timed.size() * 2 >= plain.size()) {
                chosen = timed;
            } else {
                chosen = plain;
            }
        } else {
            chosen = plain;
        }
        if (chosen.isEmpty()) return new SingingPlan(new ArrayList<Line>());
        int seedHash = seed == null ? 0 : seed.hashCode();
        int shift = seedHash & 0x7fffffff;
        List<Line> out = new ArrayList<Line>();
        int chars = 0;
        for (int i = 0; i < chosen.size() && out.size() < MAX_LINES; i++) {
            RawLine r = chosen.get(i);
            String text = r.text;
            if (text == null || text.isEmpty()) continue;
            if (chars + text.length() > MAX_CHARS) {
                if (out.isEmpty()) {
                    text = text.substring(0, Math.min(text.length(), MAX_CHARS));
                } else {
                    break;
                }
            }
            float pitch = clampProsody(PITCH_NOTES[(i + shift) % PITCH_NOTES.length]);
            float rate = clampProsody(RATE_PATTERN[(i + (shift & 3)) % RATE_PATTERN.length]);
            out.add(new Line(text, r.pauseBeforeMs, pitch, rate));
            chars += text.length();
        }
        return new SingingPlan(out);
    }

    private static float clampProsody(float v) {
        if (Float.isNaN(v)) return 1.0f;
        if (v < MIN_PROSODY) return MIN_PROSODY;
        if (v > MAX_PROSODY) return MAX_PROSODY;
        return v;
    }

    // ---------------------------------------------------------------- LRC

    private static final class TimedEntry {
        final long startMs;
        final int order;
        final String text;

        TimedEntry(long startMs, int order, String text) {
            this.startMs = startMs;
            this.order = order;
            this.text = text;
        }
    }

    private static List<RawLine> parseTimed(String lrc) {
        List<RawLine> out = new ArrayList<RawLine>();
        if (lrc == null || lrc.isEmpty()) return out;
        List<TimedEntry> entries = new ArrayList<TimedEntry>();
        int order = 0;
        String[] rawLines = lrc.split("\\r?\\n", -1);
        for (String raw : rawLines) {
            if (raw == null || raw.isEmpty()) continue;
            StringBuilder text = new StringBuilder();
            List<Long> times = new ArrayList<Long>();
            Matcher m = LRC_TIME_TAG.matcher(raw);
            int last = 0;
            boolean hasTag = false;
            while (m.find()) {
                text.append(raw, last, m.start());
                last = m.end();
                hasTag = true;
                times.add(Long.valueOf(parseLrcTime(m.group(1), m.group(2), m.group(3))));
            }
            if (!hasTag) continue; // [ar:...]/[ti:...]/純文字行（plain 已另有處理）
            text.append(raw.substring(last));
            String cleaned = cleanText(text.toString());
            if (cleaned.isEmpty()) continue;
            List<String> parts = splitLongText(cleaned);
            for (int i = 0; i < parts.size(); i++) {
                String part = parts.get(i);
                if (part.isEmpty()) continue;
                for (int t = 0; t < times.size(); t++) {
                    entries.add(new TimedEntry(times.get(t).longValue(), order++, part));
                }
            }
        }
        if (entries.isEmpty()) return out;
        Collections.sort(entries, new Comparator<TimedEntry>() {
            @Override
            public int compare(TimedEntry a, TimedEntry b) {
                if (a.startMs < b.startMs) return -1;
                if (a.startMs > b.startMs) return 1;
                return a.order < b.order ? -1 : (a.order == b.order ? 0 : 1);
            }
        });
        long prevStart = -1;
        for (TimedEntry e : entries) {
            long pause;
            if (out.isEmpty()) {
                pause = PAUSE_FIRST_MS;
            } else {
                long delta = prevStart < 0 ? -1 : e.startMs - prevStart;
                if (delta >= 4000) pause = PAUSE_SECTION_MS;
                else if (delta >= 1200) pause = PAUSE_STANZA_MS;
                else pause = PAUSE_LINE_MS;
            }
            // 完全重複嘅「同一時間同一句」通常係 LRC 重覆 tag，只要一次。
            if (!out.isEmpty()) {
                RawLine last = out.get(out.size() - 1);
                if (last.startMs == e.startMs && last.text.equals(e.text)) {
                    continue;
                }
            }
            out.add(new RawLine(e.text, e.startMs, pause));
            prevStart = e.startMs;
            if (out.size() > MAX_LINES * 2) break; // 後面 finalize 會再封頂
        }
        // 同一 timestamp 連續幾截（長句拆開）嘅後續部分只停短少少。
        fixSplitPauses(out);
        return out;
    }

    /** 將同一 timestamp 連續幾截（長句拆開）之後嘅停頓改做短停頓。 */
    private static void fixSplitPauses(List<RawLine> out) {
        for (int i = 1; i < out.size(); i++) {
            RawLine prev = out.get(i - 1);
            RawLine cur = out.get(i);
            if (cur.startMs >= 0 && cur.startMs == prev.startMs) {
                out.set(i, new RawLine(cur.text, cur.startMs, PAUSE_SPLIT_MS));
            }
        }
    }

    private static long parseLrcTime(String mm, String ss, String frac) {
        long minutes;
        long seconds;
        try {
            minutes = Long.parseLong(mm);
            seconds = Long.parseLong(ss);
        } catch (NumberFormatException e) {
            return 0L;
        }
        long ms = 0L;
        if (frac != null && !frac.isEmpty()) {
            if (frac.length() == 1) {
                ms = Long.parseLong(frac) * 100L;
            } else if (frac.length() == 2) {
                ms = Long.parseLong(frac) * 10L;
            } else {
                ms = Long.parseLong(frac.substring(0, 3));
            }
        }
        return (minutes * 60L + seconds) * 1000L + ms;
    }

    // -------------------------------------------------------------- plain

    private static List<RawLine> parsePlain(String plain) {
        List<RawLine> out = new ArrayList<RawLine>();
        if (plain == null || plain.isEmpty()) return out;
        String[] rawLines = plain.split("\\r?\\n", -1);
        boolean blankBefore = false;
        for (int i = 0; i < rawLines.length; i++) {
            String raw = rawLines[i];
            if (raw == null || raw.trim().isEmpty()) {
                blankBefore = true;
                continue;
            }
            String cleaned = cleanText(raw);
            if (cleaned.isEmpty()) continue;
            List<String> parts = splitLongText(cleaned);
            for (int p = 0; p < parts.size(); p++) {
                String part = parts.get(p);
                if (part.isEmpty()) continue;
                long pause;
                if (out.isEmpty()) {
                    pause = PAUSE_FIRST_MS;
                } else if (p > 0) {
                    pause = PAUSE_SPLIT_MS;
                } else {
                    pause = blankBefore ? PAUSE_STANZA_MS : PAUSE_LINE_MS;
                }
                out.add(new RawLine(part, -1L, pause));
            }
            blankBefore = false;
        }
        return out;
    }

    // -------------------------------------------------------------- clean

    /**
     * 清理一行歌詞：去 BOM／逐字時間 tag、摺多餘空白；純段落標籤、credits、
     * 無字（純標點／符號）一律回空字串。
     */
    static String cleanText(String raw) {
        if (raw == null) return "";
        String s = raw;
        if (s.indexOf('\uFEFF') >= 0) s = s.replace("\uFEFF", " ");
        s = LRC_WORD_TAG.matcher(s).replaceAll("");
        s = s.replace('\t', ' ').trim();
        if (s.isEmpty()) return "";
        // 摺多個連續空白做一個（唔用 regex 咁重）
        StringBuilder sb = new StringBuilder(s.length());
        boolean prevSpace = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ' ') {
                if (!prevSpace) sb.append(' ');
                prevSpace = true;
            } else {
                sb.append(c);
                prevSpace = false;
            }
        }
        s = sb.toString().trim();
        if (s.isEmpty()) return "";
        if (SECTION_ONLY.matcher(s).matches()) return "";
        if (CREDIT_LINE.matcher(s).find()) return "";
        if (!hasSingable(s)) return "";
        return s;
    }

    private static boolean hasSingable(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) return true;
        }
        return false;
    }

    private static List<String> splitLongText(String text) {
        List<String> parts = new ArrayList<String>();
        if (text == null || text.isEmpty()) return parts;
        if (text.length() <= MAX_LINE_CHARS) {
            parts.add(text);
            return parts;
        }
        int start = 0;
        int n = text.length();
        while (n - start > MAX_LINE_CHARS) {
            int maxEnd = start + MAX_LINE_CHARS;
            int cut = -1;
            for (int i = maxEnd - 1; i >= start + MAX_LINE_CHARS / 2; i--) {
                if (isBreakPoint(text.charAt(i))) {
                    cut = i + 1;
                    break;
                }
            }
            if (cut < 0) cut = maxEnd;
            if (cut > start && cut < n && Character.isLowSurrogate(text.charAt(cut))
                    && Character.isHighSurrogate(text.charAt(cut - 1))) {
                cut--;
            }
            if (cut <= start) cut = Math.min(n, start + MAX_LINE_CHARS);
            String chunk = text.substring(start, cut).trim();
            if (!chunk.isEmpty()) parts.add(chunk);
            start = cut;
            while (start < n && Character.isWhitespace(text.charAt(start))) start++;
        }
        if (start < n) {
            String tail = text.substring(start).trim();
            if (!tail.isEmpty()) parts.add(tail);
        }
        if (parts.isEmpty()) parts.add(text);
        return parts;
    }

    private static boolean isBreakPoint(char c) {
        return c == ' ' || c == '\u3000' || c == ',' || c == '\uff0c' || c == '.'
                || c == '\u3002' || c == '!' || c == '\uff01' || c == '?' || c == '\uff1f'
                || c == ';' || c == '\uff1b' || c == '\u3001' || c == ':' || c == '\uff1a';
    }

    // ----------------------------------------------------------- language

    /**
     * 粗略語言偵測（只為揀 Android TTS 聲）：
     * 有假名 → ja；有諺文 → ko；有漢字 → zh-TW（見到常用繁體字）／zh；
     * 有西里爾 → ru；其餘 en。
     */
    public static String detectLanguageTag(String text) {
        if (text == null || text.isEmpty()) return "en";
        int kana = 0;
        int hangul = 0;
        int han = 0;
        int trad = 0;
        int cyrillic = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 0x3040 && c <= 0x30FF)) {
                kana++;
            } else if ((c >= 0xAC00 && c <= 0xD7AF) || (c >= 0x1100 && c <= 0x11FF)) {
                hangul++;
            } else if (c >= 0x4E00 && c <= 0x9FFF || c >= 0x3400 && c <= 0x4DBF) {
                han++;
                if (TRADITIONAL_HINTS.indexOf(c) >= 0) trad++;
            } else if (c >= 0x0400 && c <= 0x04FF) {
                cyrillic++;
            }
        }
        if (kana > 0) return "ja";
        if (hangul > 0) return "ko";
        if (han > 0) return trad > 0 ? "zh-TW" : "zh";
        if (cyrillic > 0) return "ru";
        return "en";
    }
}
