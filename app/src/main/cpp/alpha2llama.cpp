// JNI bridge for local GGUF chat inference (llama.cpp, CPU only, armeabi-v7a).
// Java side: com.open.alpha2.LocalLlmController.
#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>
#include <ctime>

#include "llama.h"

#define TAG "Alpha2Llama"

namespace {

struct Session {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    int n_ctx = 0;
    std::string chat_template;
};

struct GenStats {
    int promptTokens = 0;
    int tokens = 0;
    long long promptMs = 0;
    long long generateMs = 0;
    double tokensPerSec = 0.0;
};

std::mutex g_mutex;
Session g_session;
GenStats g_last_stats;
std::atomic<bool> g_cancel{false};
bool g_backend_inited = false;
std::string g_last_error;
std::string g_log_tail;

static bool abortCallback(void *) {
    return g_cancel.load();
}

static void logCallback(enum ggml_log_level level, const char * text, void *) {
    if (!text) return;
    if (level == GGML_LOG_LEVEL_ERROR || level == GGML_LOG_LEVEL_WARN) {
        if (g_log_tail.size() > 1024) g_log_tail.erase(0, g_log_tail.size() - 512);
        g_log_tail += text;
        __android_log_print(level == GGML_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR : ANDROID_LOG_WARN,
                TAG, "%s", text);
    }
}

static void setError(const std::string & msg) {
    g_last_error = msg;
}

static std::string jstringToUtf8(JNIEnv * env, jstring js) {
    if (!js) return "";
    jsize n = env->GetStringLength(js);
    if (n <= 0) return "";
    const jchar * p = env->GetStringChars(js, nullptr);
    if (!p) return "";
    std::string out;
    out.reserve((size_t) n * 3);
    for (jsize i = 0; i < n; i++) {
        uint32_t cp = p[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < n) {
            uint32_t lo = p[i + 1];
            if (lo >= 0xDC00 && lo <= 0xDFFF) {
                cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                i++;
            }
        }
        if (cp < 0x80) {
            out.push_back((char) cp);
        } else if (cp < 0x800) {
            out.push_back((char) (0xC0 | (cp >> 6)));
            out.push_back((char) (0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            out.push_back((char) (0xE0 | (cp >> 12)));
            out.push_back((char) (0x80 | ((cp >> 6) & 0x3F)));
            out.push_back((char) (0x80 | (cp & 0x3F)));
        } else {
            out.push_back((char) (0xF0 | (cp >> 18)));
            out.push_back((char) (0x80 | ((cp >> 12) & 0x3F)));
            out.push_back((char) (0x80 | ((cp >> 6) & 0x3F)));
            out.push_back((char) (0x80 | (cp & 0x3F)));
        }
    }
    env->ReleaseStringChars(js, p);
    return out;
}

static jstring utf8ToJstring(JNIEnv * env, const std::string & s) {
    std::vector<jchar> out;
    out.reserve(s.size());
    size_t i = 0;
    while (i < s.size()) {
        uint32_t cp = 0;
        unsigned char c = (unsigned char) s[i++];
        if (c < 0x80) {
            cp = c;
        } else if ((c & 0xE0) == 0xC0 && i < s.size()) {
            cp = ((c & 0x1F) << 6) | ((unsigned char) s[i++] & 0x3F);
        } else if ((c & 0xF0) == 0xE0 && i + 1 < s.size()) {
            cp = ((c & 0x0F) << 12) | (((unsigned char) s[i] & 0x3F) << 6)
                    | ((unsigned char) s[i + 1] & 0x3F);
            i += 2;
        } else if ((c & 0xF8) == 0xF0 && i + 2 < s.size()) {
            cp = ((c & 0x07) << 18) | (((unsigned char) s[i] & 0x3F) << 12)
                    | (((unsigned char) s[i + 1] & 0x3F) << 6)
                    | ((unsigned char) s[i + 2] & 0x3F);
            i += 3;
        } else {
            cp = 0xFFFD;
        }
        if (cp <= 0xFFFF) {
            out.push_back((jchar) cp);
        } else {
            cp -= 0x10000;
            out.push_back((jchar) (0xD800 + (cp >> 10)));
            out.push_back((jchar) (0xDC00 + (cp & 0x3FF)));
        }
    }
    return env->NewString(out.empty() ? nullptr : out.data(), (jsize) out.size());
}

static void freeSessionLocked() {
    if (g_session.ctx) {
        llama_free(g_session.ctx);
        g_session.ctx = nullptr;
    }
    if (g_session.model) {
        llama_model_free(g_session.model);
        g_session.model = nullptr;
    }
    g_session.vocab = nullptr;
    g_session.n_ctx = 0;
    g_session.chat_template.clear();
}

static std::string trimText(const std::string & s) {
    size_t a = 0, b = s.size();
    while (a < b) {
        unsigned char c = (unsigned char) s[a];
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') a++;
        else break;
    }
    while (b > a) {
        unsigned char c = (unsigned char) s[b - 1];
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') b--;
        else break;
    }
    return s.substr(a, b - a);
}

static void stripSpecialMarkers(std::string & s) {
    static const char * markers[] = {"<|im_end|>", "<|im_start|>", "<|endoftext|>", "</s>"};
    for (const char * m : markers) {
        size_t pos;
        while ((pos = s.find(m)) != std::string::npos) {
            s.erase(pos, std::strlen(m));
        }
    }
}

static std::string fallbackSystemPrompt() {
    return "You are Alpha2, a friendly little robot assistant. "
           "Reply briefly in one or two sentences, in the same language as the user. "
           "Be cheerful and helpful.";
}

static const char * DEFAULT_TEMPLATE = "chatml";

static int32_t applyTemplate(const std::string & tmpl,
        const std::vector<llama_chat_message> & msgs, std::string & out) {
    int32_t need = llama_chat_apply_template(tmpl.c_str(), msgs.data(), msgs.size(), true, nullptr, 0);
    if (need < 0 && tmpl != DEFAULT_TEMPLATE) {
        need = llama_chat_apply_template(DEFAULT_TEMPLATE, msgs.data(), msgs.size(), true, nullptr, 0);
    }
    if (need < 0) return need;
    std::string buf((size_t) need + 1, '\0');
    int32_t written = llama_chat_apply_template(tmpl.c_str(), msgs.data(), msgs.size(), true,
            &buf[0], (int32_t) buf.size());
    if (written < 0 && tmpl != DEFAULT_TEMPLATE) {
        buf.assign((size_t) need + 1, '\0');
        written = llama_chat_apply_template(DEFAULT_TEMPLATE, msgs.data(), msgs.size(), true,
                &buf[0], (int32_t) buf.size());
    }
    if (written < 0) return written;
    if ((size_t) written > buf.size()) written = (int32_t) buf.size();
    out.assign(buf.data(), (size_t) written);
    return written;
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_open_alpha2_LocalLlmController_nativeLoad(JNIEnv * env, jclass,
        jstring jpath, jint nCtx, jint nThreads) {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_last_error.clear();
    g_log_tail.clear();
    g_cancel.store(false);
    if (g_session.ctx || g_session.model) return utf8ToJstring(env, "model already loaded");
    if (!jpath) return utf8ToJstring(env, "missing model path");
    std::string path = jstringToUtf8(env, jpath);
    if (path.empty()) return utf8ToJstring(env, "empty model path");

    if (!g_backend_inited) {
        llama_log_set(logCallback, nullptr);
        llama_backend_init();
        g_backend_inited = true;
    }

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    mp.use_mmap = true;
    mp.use_mlock = false;

    llama_model * model = llama_model_load_from_file(path.c_str(), mp);
    if (!model) {
        std::string msg = "failed to load GGUF model";
        if (!g_log_tail.empty()) msg += ": " + trimText(g_log_tail);
        setError(msg);
        return utf8ToJstring(env, msg);
    }

    const llama_vocab * vocab = llama_model_get_vocab(model);
    llama_context_params cp = llama_context_default_params();
    int ctxSize = nCtx > 0 ? (int) nCtx : 2048;
    cp.n_ctx = (uint32_t) ctxSize;
    cp.n_batch = 512;
    cp.n_ubatch = 512;
    int threads = nThreads > 0 ? (int) nThreads : 4;
    if (threads > 8) threads = 8;
    if (threads < 1) threads = 1;
    cp.n_threads = threads;
    cp.n_threads_batch = threads;
    cp.flash_attn = false;
    cp.no_perf = true;
    cp.abort_callback = abortCallback;
    cp.abort_callback_data = nullptr;

    llama_context * ctx = llama_init_from_model(model, cp);
    if (!ctx) {
        std::string msg = "failed to create llama context";
        if (!g_log_tail.empty()) msg += ": " + trimText(g_log_tail);
        llama_model_free(model);
        setError(msg);
        return utf8ToJstring(env, msg);
    }

    g_session.model = model;
    g_session.ctx = ctx;
    g_session.vocab = vocab;
    g_session.n_ctx = ctxSize;
    const char * tmpl = llama_model_chat_template(model, nullptr);
    g_session.chat_template = (tmpl && tmpl[0]) ? tmpl : DEFAULT_TEMPLATE;
    return nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_open_alpha2_LocalLlmController_nativeUnload(JNIEnv *, jclass) {
    g_cancel.store(true);
    std::lock_guard<std::mutex> lock(g_mutex);
    freeSessionLocked();
    g_last_error.clear();
    g_cancel.store(false);
}

extern "C" JNIEXPORT void JNICALL
Java_com_open_alpha2_LocalLlmController_nativeCancel(JNIEnv *, jclass) {
    g_cancel.store(true);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_open_alpha2_LocalLlmController_nativeLastError(JNIEnv * env, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return utf8ToJstring(env, g_last_error);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_open_alpha2_LocalLlmController_nativeLastStats(JNIEnv * env, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    const long long elapsedMs = g_last_stats.promptMs + g_last_stats.generateMs;
    char buf[256];
    std::snprintf(buf, sizeof(buf),
            "{\"promptTokens\":%d,\"tokens\":%d,\"promptMs\":%lld,"
            "\"generateMs\":%lld,\"elapsedMs\":%lld,\"tokensPerSec\":%.2f}",
            g_last_stats.promptTokens, g_last_stats.tokens,
            g_last_stats.promptMs, g_last_stats.generateMs, elapsedMs,
            g_last_stats.tokensPerSec);
    return utf8ToJstring(env, buf);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_open_alpha2_LocalLlmController_nativeGenerate(JNIEnv * env, jclass,
        jstring jsystem, jstring juser, jint jmaxTokens, jfloat jtemp,
        jfloat jtopP, jint jtopK, jfloat jrepeatPenalty) {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_last_error.clear();
    g_last_stats = GenStats();
    g_cancel.store(false);
    if (!g_session.ctx || !g_session.model || !g_session.vocab) {
        setError("no model loaded");
        return nullptr;
    }
    std::string systemText = jstringToUtf8(env, jsystem);
    std::string userText = jstringToUtf8(env, juser);
    if (userText.empty()) {
        setError("empty input");
        return nullptr;
    }
    if (systemText.empty()) systemText = fallbackSystemPrompt();

    std::vector<llama_chat_message> msgs;
    msgs.push_back({"system", systemText.c_str()});
    msgs.push_back({"user", userText.c_str()});
    std::string prompt;
    if (applyTemplate(g_session.chat_template, msgs, prompt) <= 0) {
        setError("failed to apply chat template");
        return nullptr;
    }

    const llama_vocab * vocab = g_session.vocab;
    int32_t nPrompt = -llama_tokenize(vocab, prompt.c_str(), (int32_t) prompt.size(),
            nullptr, 0, false, true);
    if (nPrompt <= 0) {
        setError("failed to tokenize prompt");
        return nullptr;
    }
    std::vector<llama_token> tokens((size_t) nPrompt);
    int32_t got = llama_tokenize(vocab, prompt.c_str(), (int32_t) prompt.size(),
            tokens.data(), (int32_t) tokens.size(), false, true);
    if (got <= 0) {
        setError("failed to tokenize prompt");
        return nullptr;
    }
    tokens.resize((size_t) got);

    int maxTokens = jmaxTokens > 0 ? (int) jmaxTokens : 64;
    if (maxTokens > 256) maxTokens = 256;
    int room = g_session.n_ctx - (int) tokens.size() - 4;
    if (room <= 0) {
        setError("prompt too long for context");
        return nullptr;
    }
    if (maxTokens > room) maxTokens = room;

    llama_context * ctx = g_session.ctx;
    llama_kv_cache_clear(ctx);

    const int32_t promptChunk = 512;
    size_t offset = 0;
    const auto promptStart = std::chrono::steady_clock::now();
    while (offset < tokens.size()) {
        if (g_cancel.load()) {
            setError("cancelled");
            return nullptr;
        }
        int32_t n = (int32_t) std::min<size_t>(promptChunk, tokens.size() - offset);
        llama_batch batch = llama_batch_get_one(tokens.data() + offset, n);
        int32_t rc = llama_decode(ctx, batch);
        if (rc != 0) {
            setError(rc == 1 ? "cancelled" : "llama_decode failed during prompt");
            return nullptr;
        }
        offset += (size_t) n;
    }
    const auto promptEnd = std::chrono::steady_clock::now();
    g_last_stats.promptTokens = (int) tokens.size();
    g_last_stats.promptMs = std::chrono::duration_cast<std::chrono::milliseconds>(
            promptEnd - promptStart).count();

    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler * smpl = llama_sampler_chain_init(sparams);
    if (!smpl) {
        setError("failed to create sampler");
        return nullptr;
    }
    float temp = jtemp;
    if (!(temp >= 0.0f) || temp > 2.0f) temp = 0.7f;
    if (temp <= 0.01f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_penalties(64, jrepeatPenalty > 0 ? jrepeatPenalty : 1.1f, 0.0f, 0.0f));
        int topK = jtopK > 0 ? (int) jtopK : 40;
        if (topK > 100) topK = 100;
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(topK));
        float topP = jtopP;
        if (!(topP > 0.0f) || topP > 1.0f) topP = 0.9f;
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(topP, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp));
        uint32_t seed = (uint32_t) (time(nullptr) ^ (uintptr_t) ctx);
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(seed));
    }

    std::string output;
    int nGenerated = 0;
    const auto genStart = std::chrono::steady_clock::now();
    for (int i = 0; i < maxTokens; i++) {
        if (g_cancel.load()) {
            llama_sampler_free(smpl);
            setError("cancelled");
            return nullptr;
        }
        llama_token id = llama_sampler_sample(smpl, ctx, -1);
        if (llama_vocab_is_eog(vocab, id)) break;
        char buf[256];
        int32_t pn = llama_token_to_piece(vocab, id, buf, sizeof(buf), 0, true);
        if (pn < 0) {
            std::vector<char> big((size_t) -pn);
            int32_t pn2 = llama_token_to_piece(vocab, id, big.data(), (int32_t) big.size(), 0, true);
            if (pn2 > 0) output.append(big.data(), (size_t) pn2);
        } else if (pn > 0) {
            output.append(buf, (size_t) pn);
        }
        nGenerated++;
        if (i + 1 < maxTokens) {
            llama_batch next = llama_batch_get_one(&id, 1);
            int32_t rc = llama_decode(ctx, next);
            if (rc != 0) {
                llama_sampler_free(smpl);
                setError(rc == 1 ? "cancelled" : "llama_decode failed during generation");
                return nullptr;
            }
        }
    }
    const auto genEnd = std::chrono::steady_clock::now();
    g_last_stats.tokens = nGenerated;
    g_last_stats.generateMs = std::chrono::duration_cast<std::chrono::milliseconds>(
            genEnd - genStart).count();
    if (g_last_stats.generateMs > 0 && nGenerated > 0) {
        g_last_stats.tokensPerSec =
                (double) nGenerated * 1000.0 / (double) g_last_stats.generateMs;
    }
    llama_sampler_free(smpl);
    stripSpecialMarkers(output);
    output = trimText(output);
    return utf8ToJstring(env, output);
}
