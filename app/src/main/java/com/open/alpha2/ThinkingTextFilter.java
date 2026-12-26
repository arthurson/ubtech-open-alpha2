package com.open.alpha2;

/**
 * Thinking mode 串流過濾器：略過模型推理內容，只交出最終答案。
 *
 * <p>支援兩種常見輸出：
 * <ul>
 *   <li>chat template 已經 prefill 咗 opening think tag（例如 Qwen3／MiniCPM5），
 *       生成內容直接係 reasoning，之後才出現 closing think tag；</li>
 *   <li>模型自己輸出 opening ... closing think tag。</li>
 * </ul>
 * Marker 可能被逐 token 切開，所以會 buffer 未完整嘅 tag；如果模型完全冇
 * 輸出 closing tag（可能係思考途中用完 maxTokens，或者 model 冇跟 template
 * 思考），由 native 告知 prompt 有冇 opening tag 決定要丟棄定 flush。
 */
final class ThinkingTextFilter {
    private static final String OPEN = "\u003cthink\u003e";
    private static final String CLOSE = "\u003c/think\u003e";

    private final StringBuilder pending = new StringBuilder();
    private boolean suppressing = true;
    private boolean emitStarted = false;

    /** 過濾一個 streaming piece，回傳可以顯示／朗讀嘅最終答案片段。 */
    String filter(String piece) {
        if (piece == null || piece.isEmpty()) return "";
        pending.append(piece);
        StringBuilder out = new StringBuilder();
        while (true) {
            if (suppressing) {
                int close = pending.indexOf(CLOSE);
                if (close < 0) break;
                pending.delete(0, close + CLOSE.length());
                suppressing = false;
                continue;
            }
            if (!emitStarted) {
                int start = 0;
                while (start < pending.length() && Character.isWhitespace(pending.charAt(start))) {
                    start++;
                }
                if (start > 0) pending.delete(0, start);
                if (pending.length() == 0) break;
                if (startsWith(pending, OPEN)) {
                    // 最終答案入面又有 opening think tag：下面迴圈會再進入 suppress。
                } else if (OPEN.startsWith(pending.toString())) {
                    // 可能係 opening think tag 嘅前綴，等下一段再判斷。
                    break;
                } else {
                    emitStarted = true;
                }
            }
            int open = pending.indexOf(OPEN);
            if (open >= 0) {
                if (open > 0) out.append(pending, 0, open);
                pending.delete(0, open + OPEN.length());
                suppressing = true;
                continue;
            }
            int hold = suffixPrefixLen(pending, OPEN);
            int emitLen = pending.length() - hold;
            if (emitLen > 0) {
                out.append(pending, 0, emitLen);
                pending.delete(0, emitLen);
            }
            break;
        }
        return out.toString();
    }

    /**
     * 生成完結時呼叫。
     *
     * @param promptOpenedThink native 判斷 chat template 有冇預先開咗 opening
     *     think tag；如果有，輸出冇 closing tag 即代表思考被截斷，唔可以將
     *     reasoning 當答案播出。
     */
    String finish(boolean promptOpenedThink) {
        String tail;
        if (suppressing) {
            if (promptOpenedThink || startsWithOpenIgnoringWhitespace(pending)) {
                tail = "";
            } else {
                tail = pending.toString();
                if (tail.trim().isEmpty()) tail = "";
            }
        } else {
            tail = pending.toString();
        }
        pending.setLength(0);
        return tail;
    }

    private static boolean startsWith(StringBuilder sb, String prefix) {
        if (sb.length() < prefix.length()) return false;
        for (int i = 0; i < prefix.length(); i++) {
            if (sb.charAt(i) != prefix.charAt(i)) return false;
        }
        return true;
    }

    private static boolean startsWithOpenIgnoringWhitespace(StringBuilder sb) {
        int i = 0;
        while (i < sb.length() && Character.isWhitespace(sb.charAt(i))) i++;
        int n = OPEN.length();
        if (sb.length() - i < n) return false;
        for (int j = 0; j < n; j++) {
            if (sb.charAt(i + j) != OPEN.charAt(j)) return false;
        }
        return true;
    }

    /** sb 結尾有幾多字係 marker 嘅前綴（唔包括完整 marker）。 */
    private static int suffixPrefixLen(StringBuilder sb, String marker) {
        int max = Math.min(sb.length(), marker.length() - 1);
        for (int k = max; k >= 1; k--) {
            boolean match = true;
            int start = sb.length() - k;
            for (int i = 0; i < k; i++) {
                if (sb.charAt(start + i) != marker.charAt(i)) {
                    match = false;
                    break;
                }
            }
            if (match) return k;
        }
        return 0;
    }
}
