package com.open.alpha2;

/**
 * 過濾 MNN 輸出入面唔應該讀出聲嘅內容：emoji／icon／裝飾符號／markdown 標記。
 * 氣泡同 TTS 都用同一份過濾後文字，唔會出現「TTS 跟住讀 emoji」嘅問題。
 * 逐 piece 過濾（streaming）；跨 piece 嘅 surrogate pair 會留住半邊等下一個 piece。
 */
final class PlainTextFilter {
    private char pendingHigh = 0;

    /** 過濾一個 streaming piece，回傳可安全顯示／朗讀嘅文字（可能係空字串）。 */
    String filter(String piece) {
        if (piece == null || piece.isEmpty()) return "";
        String s = piece;
        if (pendingHigh != 0) {
            s = pendingHigh + s;
            pendingHigh = 0;
        }
        if (Character.isHighSurrogate(s.charAt(s.length() - 1))) {
            pendingHigh = s.charAt(s.length() - 1);
            s = s.substring(0, s.length() - 1);
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (!shouldDrop(cp)) sb.appendCodePoint(cp);
        }
        return sb.toString();
    }

    /** 一次性過濾（完整文字用）。 */
    static String clean(String text) {
        return new PlainTextFilter().filter(text);
    }

    private static boolean shouldDrop(int cp) {
        // 保留換行／tab（給句子切分用）
        if (cp == '\n' || cp == '\t') return false;
        int type = Character.getType(cp);
        if (type == Character.CONTROL || type == Character.FORMAT
                || type == Character.SURROGATE) {
            return true;
        }
        // Emoji、icon、dingbats、星光／音樂等裝飾符號（Unicode So／Sk）
        if (type == Character.OTHER_SYMBOL || type == Character.MODIFIER_SYMBOL) {
            return true;
        }
        // emoji variation selector、keycap 組合符號
        if (cp == 0xFE0E || cp == 0xFE0F || cp == 0x20E3) return true;
        // 國旗 regional indicators
        if (cp >= 0x1F1E6 && cp <= 0x1F1FF) return true;
        // 箭嘴／雜項技術符號／幾何圖形
        if (cp >= 0x2190 && cp <= 0x21FF) return true;
        if (cp >= 0x2300 && cp <= 0x23FF) return true;
        if (cp >= 0x25A0 && cp <= 0x25FF) return true;
        // 圓圈數字（① ②…）
        if (cp >= 0x2460 && cp <= 0x24FF) return true;
        // bullet 類
        if (cp == 0x2022 || cp == 0x2023 || cp == 0x2043 || cp == 0x25E6) return true;
        // markdown／裝飾 ASCII：* ` # _ ~
        if (cp == '*' || cp == '`' || cp == '#' || cp == '_' || cp == '~') return true;
        return false;
    }
}
