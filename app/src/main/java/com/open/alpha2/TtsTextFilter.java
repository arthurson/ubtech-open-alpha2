package com.open.alpha2;

/**
 * TTS 出聲前文字過濾：只保留真正要讀出嚟嘅文字（字母、數字、組合附標），
 * 標點符號／裝飾符號／emoji 一律唔送入 engine，避免 TTS 讀出標點名或雜音。
 * 氣泡顯示用原本文字，唔受影響；只喺 TtsCenter 真正 speak 之前用。
 */
final class TtsTextFilter {
    private TtsTextFilter() {}

    /** 將一段文字過濾成只含可朗讀文字嘅版本；冇文字剩就回空字串。 */
    static String forSpeech(String text) {
        if (text == null || text.isEmpty()) return "";
        // 先同氣泡共用過濾：emoji／icon／裝飾符號／markdown 標記。
        String cleaned = PlainTextFilter.clean(text);
        if (cleaned.isEmpty()) return "";
        StringBuilder out = new StringBuilder(cleaned.length());
        boolean pendingSpace = false;
        for (int i = 0; i < cleaned.length(); ) {
            int cp = cleaned.codePointAt(i);
            i += Character.charCount(cp);
            if (isSpace(cp)) {
                if (out.length() > 0) pendingSpace = true;
                continue;
            }
            if (isSpeakable(cp)) {
                if (pendingSpace && out.length() > 0) {
                    int prev = out.codePointBefore(out.length());
                    // 中文／日文／韓文標點前後唔補空格，英文／數字先補，
                    // 避免「Hello,world」黏成「Helloworld」。
                    if (!(isCjk(prev) && isCjk(cp))) out.append(' ');
                }
                pendingSpace = false;
                out.appendCodePoint(cp);
            } else if (out.length() > 0) {
                // 標點／符號：如果後面仲有文字，當佢係分隔位（英數要補空格）。
                int next = nextSpeakable(cleaned, i);
                if (next >= 0) {
                    int prev = out.codePointBefore(out.length());
                    boolean apostrophe = isApostrophe(cp);
                    if (!apostrophe && !(isCjk(prev) && isCjk(next))) {
                        pendingSpace = true;
                    }
                }
            }
        }
        return out.toString();
    }

    private static boolean isSpace(int cp) {
        return Character.isWhitespace(cp) || Character.isSpaceChar(cp);
    }

    /** 字母、數字、組合附標（例如粵語／歐洲語重音符號）先算「文字」。 */
    private static boolean isSpeakable(int cp) {
        if (Character.isLetterOrDigit(cp)) return true;
        int type = Character.getType(cp);
        return type == Character.NON_SPACING_MARK
                || type == Character.COMBINING_SPACING_MARK
                || type == Character.ENCLOSING_MARK;
    }

    private static int nextSpeakable(String s, int fromIndex) {
        for (int i = fromIndex; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (isSpace(cp)) return -1; // 後面係空白，交由空白本身決定補位
            if (isSpeakable(cp)) return cp;
        }
        return -1;
    }

    private static boolean isApostrophe(int cp) {
        return cp == '\'' || cp == '\u2019' || cp == '\u02BC';
    }

    private static boolean isCjk(int cp) {
        return (cp >= 0x3040 && cp <= 0x30FF)   // 平假名／片假名
                || (cp >= 0x3400 && cp <= 0x4DBF) // CJK Extension A
                || (cp >= 0x4E00 && cp <= 0x9FFF) // CJK Unified Ideographs
                || (cp >= 0xAC00 && cp <= 0xD7AF) // 諺文音節
                || (cp >= 0xF900 && cp <= 0xFAFF) // CJK Compatibility Ideographs
                || (cp >= 0x20000 && cp <= 0x2FA1F); // CJK Extension B+
    }
}
