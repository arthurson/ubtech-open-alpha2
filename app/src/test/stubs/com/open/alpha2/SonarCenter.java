package com.open.alpha2;

/** JVM 測試用 stub：只提供 McpResult（與真 SonarCenter.McpResult 一樣），因為真 SonarCenter 拖住硬件。 */
public final class SonarCenter {
    private SonarCenter() {}

    public static final class McpResult {
        public final boolean isError;
        public final String resultText;
        McpResult(boolean isError, String resultText) {
            this.isError = isError;
            this.resultText = resultText;
        }
        static McpResult ok(String resultText) { return new McpResult(false, resultText); }
        static McpResult err(String resultText) { return new McpResult(true, resultText); }
        static McpResult missingArg(String name) { return err("missing required argument: " + name); }
    }
}
