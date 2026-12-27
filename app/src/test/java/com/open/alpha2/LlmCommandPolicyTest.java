package com.open.alpha2;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class LlmCommandPolicyTest {
    private static boolean zh(String op, int layer, String input, String q) {
        return LlmCommandPolicy.isCommand("FUNCTION", op, true, layer, "zh", input, q);
    }

    @Test
    public void routes() {
        assertTrue(zh(null, 0, "跳舞", "跳舞"));
        assertTrue(zh(null, 1, "幫我跳舞啦", "跳舞"));
        assertTrue(zh(null, 1, "跳舞好唔好", "跳舞"));
        assertFalse(zh(null, 1, "唔好跳舞", "跳舞"));
        assertFalse(zh(null, 1, "你鍾唔鍾意跳舞", "跳舞"));
        assertFalse(zh(null, 1, "我尋日睇咗一場好精彩嘅跳舞表演", "跳舞"));
        assertFalse(zh(null, 3, "跳五", "跳舞"));
        assertTrue(zh("poweroff", 0, "關機", "關機"));
        assertFalse(zh("poweroff", 1, "幫我關機", "關機"));
        assertFalse(LlmCommandPolicy.isCommand("CHAT", null, true, 0, "zh", "你好", "你好"));
    }
}
