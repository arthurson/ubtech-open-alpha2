package com.open.alpha2;

/** 零依賴單元測試（不用 JUnit）。執行：python scripts/test-apivalidator.py */
public final class LlmCommandPolicyTest {
    private static boolean zh(String op, int layer, String input, String q) {
        return LlmCommandPolicy.isCommand("FUNCTION", op, true, layer, "zh", input, q);
    }

    private static int failed = 0;
    private static int n = 0;

    private static void assertTrue(boolean v) {
        n++;
        if (!v) {
            failed++;
            System.out.println("FAIL LlmCommandPolicyTest case #" + n);
        }
    }

    private static void assertFalse(boolean v) {
        assertTrue(!v);
    }

    public static void main(String[] args) {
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
        System.out.println("LlmCommandPolicyTest: passed=" + (n - failed) + " failed=" + failed);
        if (failed > 0) System.exit(1);
    }
}
