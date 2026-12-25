package com.open.alpha2;

import java.util.List;
import java.util.Map;

/**
 * 本地 LLM（GGUF / llama.cpp）endpoint 層：models／load／status／unload／
 * generate／chat 開關／catalog／download／download_status／download_cancel。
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
                + ",\"name\":" + JsonUtil.quote(m.fileName)
                + ",\"sizeMb\":" + (m.sizeBytes / 1048576L)
                + ",\"sizeBytes\":" + m.sizeBytes + "}";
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
        sb.append(",\"chatEnabled\":").append(llm.isChatEnabled());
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
        sb.append("],\"download\":").append(downloadInnerJson());
        sb.append('}');
        return HttpServer.ApiResponse.ok(sb.toString());
    }

    private String downloadInnerJson() {
        try {
            String full = llm.downloadStatusJson();
            int i = full.indexOf("\"state\"");
            if (i < 0) return "null";
            return "{" + full.substring(i);
        } catch (Throwable e) {
            return "null";
        }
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
        sb.append(",\"chatEnabled\":").append(llm.isChatEnabled());
        sb.append(",\"nCtx\":").append(LocalLlmController.DEFAULT_N_CTX);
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
                LocalLlmController.DEFAULT_SYSTEM_PROMPT);
        int maxTokens = ApiValidator.optionalIntRange(query, "max_tokens", 1, 256, 64);
        float temperature = ApiValidator.optionalFloatRange(query, "temperature", 0.0, 2.0, 0.7f);
        float topP = ApiValidator.optionalFloatRange(query, "top_p", 0.05, 1.0, 0.9f);
        int topK = ApiValidator.optionalIntRange(query, "top_k", 1, 100, 40);
        float repeatPenalty = ApiValidator.optionalFloatRange(query, "repeat_penalty", 1.0, 2.0, 1.1f);
        LocalLlmController.GenerateResult r = llm.generate(text, system, maxTokens,
                temperature, topP, topK, repeatPenalty);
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

    public HttpServer.ApiResponse llmChatGet() {
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"enabled\":" + llm.isChatEnabled() + "}");
    }

    public HttpServer.ApiResponse llmChatSet(Map<String, String> query) {
        boolean enabled = ApiValidator.requireBoolean(query, "enabled");
        llm.setChatEnabled(enabled);
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"enabled\":" + enabled + "}");
    }

    public HttpServer.ApiResponse llmCatalog() {
        return HttpServer.ApiResponse.ok(LocalLlmController.catalogJson());
    }

    public HttpServer.ApiResponse llmDownload(Map<String, String> query) {
        String model = ApiValidator.require(query, "model");
        if (!LocalLlmController.isDownloadable(model)) {
            return HttpServer.ApiResponse.error("unknown downloadable model: " + model);
        }
        String err = llm.startDownload(model);
        if (err != null) {
            if (err.startsWith("already exists") || err.startsWith("already downloading")) {
                return HttpServer.ApiResponse.ok(llm.downloadStatusJson());
            }
            return HttpServer.ApiResponse.error(err);
        }
        return HttpServer.ApiResponse.ok(llm.downloadStatusJson());
    }

    public HttpServer.ApiResponse llmDownloadStatus() {
        return HttpServer.ApiResponse.ok(llm.downloadStatusJson());
    }

    public HttpServer.ApiResponse llmDownloadCancel() {
        String err = llm.cancelDownload();
        if (err != null) return HttpServer.ApiResponse.error(err);
        return HttpServer.ApiResponse.ok(llm.downloadStatusJson());
    }
}
