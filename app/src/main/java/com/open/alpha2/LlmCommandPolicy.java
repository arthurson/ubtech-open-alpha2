package com.open.alpha2;

/**
 * 本地 LLM ready 時分流：明確指令行離線語意庫，其他交俾 LLM
 * （純 java.*，方便單元測試；見 SemanticCenter）。
 */
final class LlmCommandPolicy {
    private LlmCommandPolicy() {}

    /** 否定／問意見嘅字眼（已正規化、繁體）；問法本身有就唔算。 */
    private static final String[] BLOCKERS = {
        "唔好", "唔使", "唔想", "不要", "不用", "不想", "別", "鍾意", "鍾唔鍾", "喜歡", "點解", "為什麼",
        "dont", "donot", "never", "stop", "why", "like", "what"
    };

    /**
     * @param input    正規化咗嘅用戶輸入
     * @param question 正規化咗嘅命中問法
     * @param layer    0 精確／1 包含／2 以上模糊（一律交 LLM）
     */
    static boolean isCommand(String type, String operation, boolean matched, int layer,
            String lang, String input, String question) {
        if (!matched || !("ACTION".equals(type) || "FUNCTION".equals(type))) return false;
        if (layer == 0) return true;
        // 包含配對只限中英文（否定詞表只有呢兩種）。
        if (layer != 1 || !("zh".equals(lang) || "en".equals(lang))) return false;
        // 關機／重啟／省電誤中代價太大，一定要精確。
        if ("poweroff".equals(operation) || "reboot".equals(operation)
                || "powersave".equals(operation)) return false;
        if (input == null || question == null || question.length() < 2) return false;
        if (input.length() - question.length() > ("zh".equals(lang) ? 6 : 12)) return false;
        // 「跳舞好唔好」係請求，唔係否定。
        String rest = input.replace("好唔好", "");
        for (String word : BLOCKERS) {
            if (rest.contains(word) && !question.contains(word)) return false;
        }
        return true;
    }
}
