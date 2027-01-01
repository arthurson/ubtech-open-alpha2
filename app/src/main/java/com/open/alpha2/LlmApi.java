package com.open.alpha2;

import java.util.List;
import java.util.Map;

/**
 * 本地 LLM（MNN-LLM）endpoint 層：models／load／status／unload／
 * generate／thinking 開關／輸出 token 上限。
 *
 * <p>全部薄 delegate，實際狀態機同 native 呼叫喺 {@link LocalLlmController}。
 */
public final class LlmApi {
    private final LocalLlmController llm;

    public LlmApi(LocalLlmController llm) {
        this.llm = llm;
    }

    private static String modelJson(LocalLlmController.LlmModelInfo m) {
        return "{\"id\":" + JsonUtil.quote(m.id)
                + ",\"name\":" + JsonUtil.quote(m.displayName)
                + ",\"displayName\":" + JsonUtil.quote(m.displayName)
                + ",\"sizeMb\":" + (m.sizeBytes / 1048576L)
                + ",\"sizeBytes\":" + m.sizeBytes
                + ",\"backend\":\"MNN\""
                + ",\"thinkingSupported\":" + m.supportsThinking + "}";
    }

    public HttpServer.ApiResponse llmModels() {
        StringBuilder sb = new StringBuilder("{\"ok\":true");
        sb.append(",\"supported\":").append(LocalLlmController.isNativeAvailable());
        sb.append(",\"state\":\"").append(llm.getState().name().toLowerCase(java.util.Locale.US)).append('"');
        sb.append(",\"model\":").append(llm.getModelId() == null ? "null"
                : JsonUtil.quote(llm.getModelId()));
        sb.append(",\"loading\":").append(llm.getLoadingId() == null ? "null"
                : JsonUtil.quote(llm.getLoadingId()));
        sb.append(",\"generating\":").append(llm.isGenerating());
        sb.append(",\"maxTokens\":").append(llm.getMaxTokens());
        sb.append(",\"thinkingSupported\":").append(llm.isThinkingSupported());
        sb.append(",\"thinkingEnabled\":").append(llm.isThinkingEnabled());
        if (llm.getLastError() != null) {
            sb.append(",\"message\":").append(JsonUtil.quote(llm.getLastError()));
        }
        sb.append(",\"models\":[");
        List<LocalLlmController.LlmModelInfo> models = LocalLlmController.scanModels();
        boolean first = true;
        for (LocalLlmController.LlmModelInfo m : models) {
            if (!first) sb.append(',');
            first = false;
            sb.append(modelJson(m));
        }
        sb.append("]}");
        return HttpServer.ApiResponse.ok(sb.toString());
    }

    public HttpServer.ApiResponse llmStatus() {
        StringBuilder sb = new StringBuilder("{\"ok\":true");
        sb.append(",\"supported\":").append(LocalLlmController.isNativeAvailable());
        sb.append(",\"state\":\"").append(llm.getState().name().toLowerCase(java.util.Locale.US)).append('"');
        sb.append(",\"model\":").append(llm.getModelId() == null ? "null"
                : JsonUtil.quote(llm.getModelId()));
        sb.append(",\"loading\":").append(llm.getLoadingId() == null ? "null"
                : JsonUtil.quote(llm.getLoadingId()));
        sb.append(",\"generating\":").append(llm.isGenerating());
        sb.append(",\"maxTokens\":").append(llm.getMaxTokens());
        sb.append(",\"thinkingSupported\":").append(llm.isThinkingSupported());
        sb.append(",\"thinkingEnabled\":").append(llm.isThinkingEnabled());
        if (llm.getLastError() != null) {
            sb.append(",\"message\":").append(JsonUtil.quote(llm.getLastError()));
        }
        sb.append('}');
        return HttpServer.ApiResponse.ok(sb.toString());
    }

    public HttpServer.ApiResponse llmLoad(Map<String, String> query) {
        String model = ApiValidator.require(query, "model");
        String err = llm.loadModel(model);
        if (err != null) return HttpServer.ApiResponse.error(err);
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"loading\":"
                + JsonUtil.quote(model) + "}");
    }

    public HttpServer.ApiResponse llmUnload() {
        llm.unload();
        return HttpServer.ApiResponse.okTrue();
    }

    public HttpServer.ApiResponse llmCancel() {
        llm.cancelGeneration();
        return HttpServer.ApiResponse.okTrue();
    }

    public HttpServer.ApiResponse llmGenerate(Map<String, String> query) {
        String text = ApiValidator.require(query, "text");
        String system = ApiValidator.optional(query, "system",
                llm.getSystemPrompt());
        int maxTokens = ApiValidator.optionalIntRange(query, "max_tokens", 1, 256,
                llm.getMaxTokens());
        float temperature = ApiValidator.optionalFloatRange(query, "temperature", 0.0, 2.0, -1f);
        float topP = ApiValidator.optionalFloatRange(query, "top_p", 0.05, 1.0, -1f);
        int topK = ApiValidator.optionalIntRange(query, "top_k", 1, 100, -1);
        float repeatPenalty = ApiValidator.optionalFloatRange(query, "repeat_penalty", 1.0, 2.0, -1f);
        final String streamId = ApiValidator.optional(query, "stream_id", "");
        LocalLlmController.TokenSink sink = streamId.isEmpty() ? null
                : new LocalLlmController.TokenSink() {
            @Override public void onToken(String piece) {
                EventBus.get().publish("llm_reply", "{\"id\":" + JsonUtil.quote(streamId)
                        + ",\"phase\":\"delta\",\"delta\":" + JsonUtil.quote(piece) + "}");
            }
        };
        LocalLlmController.GenerateResult r = llm.generate(text, system, maxTokens,
                temperature, topP, topK, repeatPenalty, sink);
        if (!r.ok()) return HttpServer.ApiResponse.error(r.error);
        String mid = llm.getModelId();
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"reply\":")
                .append(JsonUtil.quote(r.reply))
                .append(",\"model\":").append(mid == null ? "null" : JsonUtil.quote(mid));
        if (r.stats != null) {
            sb.append(",\"tokens\":").append(r.stats.tokens)
                    .append(",\"promptTokens\":").append(r.stats.promptTokens)
                    .append(",\"promptMs\":").append(r.stats.promptMs)
                    .append(",\"generateMs\":").append(r.stats.generateMs)
                    .append(",\"elapsedMs\":").append(r.stats.elapsedMs)
                    .append(",\"tokensPerSec\":")
                    .append(String.format(java.util.Locale.US, "%.2f", r.stats.tokensPerSec));
        }
        sb.append('}');
        return HttpServer.ApiResponse.ok(sb.toString());
    }

    public HttpServer.ApiResponse llmSettingsGet() {
        String id = llm.getModelId();
        float temp = id == null ? -1f : llm.getTemperature(id);
        float rep = id == null ? -1f : llm.getRepetitionPenalty(id);
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"autoLoad\":" + llm.isAutoLoadEnabled()
                + ",\"historyRounds\":" + llm.getHistoryRounds()
                + ",\"model\":" + (id == null ? "null" : JsonUtil.quote(id))
                + ",\"temperature\":" + (temp < 0 ? "null" : String.valueOf(temp))
                + ",\"topP\":" + (id == null || llm.getTopP(id) < 0 ? "null" : String.valueOf(llm.getTopP(id)))
                + ",\"topK\":" + (id == null || llm.getTopK(id) < 0 ? "null" : String.valueOf(llm.getTopK(id)))
                + ",\"minP\":" + (id == null || llm.getMinP(id) < 0 ? "null" : String.valueOf(llm.getMinP(id)))
                + ",\"repetitionPenalty\":" + (rep < 0 ? "null" : String.valueOf(rep))
                + ",\"threads\":" + llm.getThreads()
                + ",\"maxThreads\":" + LocalLlmController.maxThreads()
                + ",\"useMmap\":" + llm.isMmapEnabled()
                + ",\"commandDirect\":"
                + llm.isCommandDirectEnabled() + ",\"talkGesture\":" + llm.isTalkGestureEnabled()
                + ",\"systemPrompt\":" + JsonUtil.quote(llm.getSystemPrompt())
                + ",\"defaultSystemPrompt\":"
                + JsonUtil.quote(LocalLlmController.DEFAULT_SYSTEM_PROMPT) + "}");
    }

    /** 只改有帶嘅參數；system_prompt 帶 reset_prompt=true 就還原預設。 */
    public HttpServer.ApiResponse llmSettingsSet(Map<String, String> query) {
        if (query.containsKey("command_direct")) {
            llm.setCommandDirectEnabled(ApiValidator.requireBoolean(query, "command_direct"));
        }
        if (query.containsKey("talk_gesture")) {
            llm.setTalkGestureEnabled(ApiValidator.requireBoolean(query, "talk_gesture"));
        }
        if (query.containsKey("reset_prompt")
                && ApiValidator.requireBoolean(query, "reset_prompt")) {
            llm.setSystemPrompt("");
        } else if (query.containsKey("system_prompt")) {
            llm.setSystemPrompt(query.get("system_prompt"));
        }
        if (query.containsKey("auto_load")) {
            llm.setAutoLoadEnabled(ApiValidator.requireBoolean(query, "auto_load"));
        }
        if (query.containsKey("history_rounds")) {
            llm.setHistoryRounds(ApiValidator.requireIntRange(query, "history_rounds",
                    0, LocalLlmController.MAX_HISTORY_ROUNDS));
        }
        boolean reload = false;
        if (query.containsKey("threads")) {
            llm.setThreads(ApiValidator.requireIntRange(query, "threads",
                    0, LocalLlmController.maxThreads()));
            reload = true;
        }
        if (query.containsKey("use_mmap")) {
            llm.setMmapEnabled(ApiValidator.requireBoolean(query, "use_mmap"));
            reload = true;
        }
        if (query.containsKey("clear_mmap")
                && ApiValidator.requireBoolean(query, "clear_mmap")) {
            llm.clearMmapCache();
            reload = true;
        }
        boolean reset = query.containsKey("reset_sampling")
                && ApiValidator.requireBoolean(query, "reset_sampling");
        Float temp = reset ? Float.valueOf(-1f) : optionalFloat(query, "temperature");
        Float rep = reset ? Float.valueOf(-1f) : optionalFloat(query, "repetition_penalty");
        Float topP = reset ? Float.valueOf(-1f) : optionalFloat(query, "top_p");
        Float topK = reset ? Float.valueOf(-1f) : optionalFloat(query, "top_k");
        Float minP = reset ? Float.valueOf(-1f) : optionalFloat(query, "min_p");
        if (temp != null || topP != null || topK != null || minP != null || rep != null) {
            String id = llm.getModelId();
            if (id == null) return HttpServer.ApiResponse.error("no local LLM model loaded");
            llm.setSampling(id, temp, topP, topK, minP, rep);
        }
        if (reload) {
            String err = llm.reload();
            if (err != null) return HttpServer.ApiResponse.error(err);
        }
        return llmSettingsGet();
    }

    private static Float optionalFloat(Map<String, String> query, String key) {
        String v = query.get(key);
        if (v == null) return null;
        try {
            float f = Float.parseFloat(v);
            return Float.isNaN(f) || f < 0 ? null : f;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public HttpServer.ApiResponse llmHistoryClear() {
        llm.clearHistory();
        return HttpServer.ApiResponse.okTrue();
    }

    public HttpServer.ApiResponse llmMaxTokensGet() {
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"maxTokens\":"
                + llm.getMaxTokens() + "}");
    }

    public HttpServer.ApiResponse llmMaxTokensSet(Map<String, String> query) {
        int maxTokens = ApiValidator.requireIntRange(query, "max_tokens",
                LocalLlmController.MIN_MAX_TOKENS, LocalLlmController.MAX_MAX_TOKENS);
        llm.setMaxTokens(maxTokens);
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"maxTokens\":"
                + llm.getMaxTokens() + "}");
    }

    public HttpServer.ApiResponse llmThinkingGet() {
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"supported\":"
                + llm.isThinkingSupported() + ",\"enabled\":" + llm.isThinkingEnabled() + "}");
    }

    public HttpServer.ApiResponse llmThinkingSet(Map<String, String> query) {
        boolean enabled = ApiValidator.requireBoolean(query, "enabled");
        if (!llm.isReady()) {
            return HttpServer.ApiResponse.error("no local LLM model loaded");
        }
        if (!llm.isThinkingSupported()) {
            return HttpServer.ApiResponse.error("current model does not support thinking mode");
        }
        llm.setThinkingPrefEnabled(enabled);
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"supported\":"
                + llm.isThinkingSupported() + ",\"enabled\":" + llm.isThinkingEnabled() + "}");
    }

}
