package com.open.alpha2;

import java.util.ArrayList;
import java.util.List;

/** 將串流文字切成可以即刻讀嘅句子。 */
final class SentenceSplitter {
    private final StringBuilder buf = new StringBuilder();

    List<String> add(String piece) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < piece.length(); i++) {
            char c = piece.charAt(i);
            // 英文 . , 要等到後面見到空白先切，避免切開 3.14／1,000。
            if (Character.isWhitespace(c) && buf.length() > 0) {
                char prev = buf.charAt(buf.length() - 1);
                if (prev == '.') {
                    flush(out);
                } else if (prev == ',') {
                    // 逗號子句也切（例如 "Sure,"），TTS 不用等成句。
                    if (buf.length() >= 4) flush(out);
                }
            }
            buf.append(c);
            if ("。！？!?；;\n".indexOf(c) >= 0) {
                flush(out);
            } else if (c == '，' && buf.length() >= 3) {
                // 中文逗號：兩個字以上就切（例「好的，」），TTS 不用等成句。
                flush(out);
            }
        }
        return out;
    }

    String rest() {
        String s = buf.toString().trim();
        buf.setLength(0);
        return s;
    }

    private void flush(List<String> out) {
        String s = rest();
        if (!s.isEmpty()) {
            out.add(s);
        }
    }
}
