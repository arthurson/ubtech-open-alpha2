// JNI bridge for local MNN-LLM chat (CPU). Java side: com.open.alpha2.MnnLlmNative.
#include <jni.h>

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

#include "llm/llm.hpp"

using MNN::Transformer::ChatMessages;
using MNN::Transformer::Llm;
using MNN::Transformer::LlmStatus;

namespace {

std::mutex g_mutex;
Llm * g_llm = nullptr;
std::atomic<bool> g_cancel{false};
std::atomic<bool> g_last_prompt_opens_think{false};
std::string g_last_error;
std::string g_last_stats = "{}";

// 語音對話保留近期幾輪 history，等 MNN prompt_cache 可以重用上一輪嘅 KV：
// 第一輪 full prefill；之後只 prefill 新增嘅 user suffix。HTTP /llm/generate
// 維持無狀態（每次 reset、清 history）。最多 8 條 message＝4 輪問答，之後
// 下次對話自動 reset 由短 system prompt 重建，避免 history／KV 無限增長。
// 記憶輪數 ×2（一問一答）；由 nativeSetHistoryRounds 改。
std::atomic<size_t> g_max_history_messages{8};
// 上下文長度（tokens，包埋預留俾回覆嘅位）。RK3288 實測 prefill 約 60ms/token，
// 所以要細：超過就只留最近一問一答，令重新 prefill 保持喺幾秒內。
constexpr size_t kContextTokens = 512;
ChatMessages g_history;
// HTTP 測試生成用過 KV，下一輪語音要由 history 重新 prefill。
bool g_kv_dirty = false;
// card 嘅取樣設定（負數＝跟 config.json）。獨立一把鎖，生成中改設定唔使等。
struct Sampling { float temperature = -1, topP = -1; int topK = -1; float minP = -1, repetition = -1; };
std::mutex g_sampling_mutex;
Sampling g_sampling;
std::string g_history_system;
bool g_history_thinking = false;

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

// 將 out 入面新增、而且 UTF-8 完整嘅部分交俾 Java TokenSink。
static void emitDelta(JNIEnv * env, jobject sink, jmethodID mid, const std::string & out, size_t & sent) {
    if (!sink || !mid || out.size() <= sent) return;
    size_t end = out.size(), lead = end;
    while (lead > sent && ((unsigned char) out[lead - 1] & 0xC0) == 0x80) lead--;
    if (lead > sent) {
        const unsigned char c = (unsigned char) out[lead - 1];
        const size_t need = c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : c >= 0xC0 ? 2 : 1;
        if (end - (lead - 1) < need) end = lead - 1;
    }
    if (end <= sent) return;
    jstring js = utf8ToJstring(env, out.substr(sent, end - sent));
    sent = end;
    env->CallVoidMethod(sink, mid, js);
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(js);
}

static jmethodID sinkMethod(JNIEnv * env, jobject sink) {
    if (!sink) return nullptr;
    jclass cls = env->GetObjectClass(sink);
    jmethodID mid = env->GetMethodID(cls, "onToken", "(Ljava/lang/String;)V");
    env->DeleteLocalRef(cls);
    return mid;
}

void clearHistoryLocked(bool resetLlm) {
    g_history.clear();
    g_history_system.clear();
    g_history_thinking = false;
    if (resetLlm && g_llm) {
        g_llm->reset();
    }
}

void freeLocked() {
    clearHistoryLocked(false);
    if (g_llm) {
        Llm::destroy(g_llm);
        g_llm = nullptr;
    }
}

// 負數＝跟模型 config.json；全部負數就回空字串。用 snake_case key，
// 因為 engine 讀 top_p／top_k／min_p 優先過 topP／topK／minP。
std::string samplerJson(float temperature, float topP, int topK, float minP, float repetition) {
    if (temperature < 0 && topP < 0 && topK < 0 && minP < 0 && repetition < 0) return "";
    if (temperature == 0.0f) return "{\"sampler_type\":\"greedy\"}";  // 避免除以零
    std::string o = "{\"sampler_type\":\"mixed\","
            "\"mixed_samplers\":[\"topK\",\"topP\",\"min_p\",\"temperature\"]";
    if (temperature > 0) o += ",\"temperature\":" + std::to_string(temperature);
    if (topP >= 0) o += ",\"top_p\":" + std::to_string(topP);
    if (topK >= 0) o += ",\"top_k\":" + std::to_string(topK);
    if (minP >= 0) o += ",\"min_p\":" + std::to_string(minP);
    if (repetition >= 0) o += ",\"repetition_penalty\":" + std::to_string(repetition);
    return o + "}";
}

// 單次請求覆蓋取樣參數，離開 scope（包括 cancel／error）自動還原。
struct SamplerOverride {
    Llm * llm;
    std::shared_ptr<MNN::Transformer::Sampler> previous;
    SamplerOverride(Llm * l, const std::string & json) : llm(l) {
        if (!json.empty()) previous = llm->swapSampler(json);
    }
    ~SamplerOverride() {
        if (previous) llm->restoreSampler(previous);
    }
};

} // namespace

#define JNI_FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_open_alpha2_MnnLlmNative_##name

JNI_FN(jstring, nativeLoad)(JNIEnv * env, jclass, jstring jconfig, jint nThreads, jstring jmmapDir) {
    std::lock_guard<std::mutex> lock(g_mutex);
    freeLocked();
    g_cancel.store(false);
    Llm * llm = Llm::createLLM(jstringToUtf8(env, jconfig));
    if (!llm) return utf8ToJstring(env, "failed to create MNN LLM (bad config.json?)");
    // Sampling parameters come from config.json; card overrides apply per generation.
    // prompt_cache: 語音 chat 重用上一輪 KV（見 nativeGenerate keepHistory）。
    llm->set_config("{\"backend_type\":\"cpu\",\"thread_num\":"
            + std::to_string(nThreads)
            + ",\"precision\":\"low\",\"memory\":\"low\",\"prompt_cache\":true}");
    const std::string mmapDir = jstringToUtf8(env, jmmapDir);
    if (!mmapDir.empty()) {
        // mmap_size 預設 1024MB，32-bit 位址空間好易 map 唔到，改細。
        llm->set_config("{\"use_mmap\":true,\"use_cached_mmap\":true,"
                "\"mmap_size\":64,\"tmp_path\":\"" + mmapDir + "\"}");
    } else {
        // 用家熄咗 mmap 就明確 override，唔好靠 MNN 預設。
        llm->set_config("{\"use_mmap\":false,\"use_cached_mmap\":false}");
    }
    if (!llm->load()) {
        Llm::destroy(llm);
        return utf8ToJstring(env, "failed to load MNN model (missing file or incompatible export)");
    }
    g_llm = llm;
    return nullptr;
}

JNI_FN(void, nativeUnload)(JNIEnv *, jclass) {
    g_cancel.store(true);
    std::lock_guard<std::mutex> lock(g_mutex);
    freeLocked();
    g_cancel.store(false);
}

JNI_FN(void, nativeSetSampling)(JNIEnv *, jclass, jfloat temperature, jfloat topP, jint topK, jfloat minP, jfloat repetitionPenalty) {
    std::lock_guard<std::mutex> lock(g_sampling_mutex);
    g_sampling = {temperature, topP, (int) topK, minP, repetitionPenalty};
}

JNI_FN(void, nativeSetHistoryRounds)(JNIEnv *, jclass, jint rounds) {
    g_max_history_messages.store(static_cast<size_t>(rounds) * 2);
}

JNI_FN(void, nativeResetHistory)(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    clearHistoryLocked(true);
    g_cancel.store(false);
}

JNI_FN(void, nativeCancel)(JNIEnv *, jclass) {
    g_cancel.store(true);
}

JNI_FN(jstring, nativeLastError)(JNIEnv * env, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return utf8ToJstring(env, g_last_error);
}

JNI_FN(jboolean, nativeLastPromptOpenedThinking)(JNIEnv *, jclass) {
    return g_last_prompt_opens_think.load() ? JNI_TRUE : JNI_FALSE;
}

JNI_FN(jstring, nativeLastStats)(JNIEnv * env, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return utf8ToJstring(env, g_last_stats);
}

JNI_FN(jstring, nativeGenerate)(JNIEnv * env, jclass, jstring jsystem, jstring juser, jint maxTokens, jboolean enableThinking, jboolean keepHistory, jfloat temperature, jfloat topP, jint topK, jfloat repetitionPenalty, jobject sink) {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_last_error.clear();
    g_last_stats = "{}";
    g_last_prompt_opens_think.store(false);
    g_cancel.store(false);
    if (!g_llm) {
        g_last_error = "no model loaded";
        return nullptr;
    }
    const int limit = maxTokens <= 0 ? 64 : (maxTokens > 256 ? 256 : (int) maxTokens);
    const bool thinking = enableThinking == JNI_TRUE;
    const bool keep_history = keepHistory == JNI_TRUE;
    const std::string systemText = jstringToUtf8(env, jsystem);
    const std::string userText = jstringToUtf8(env, juser);

    if (!keep_history) {
        // HTTP /llm/generate: stateless，只清 KV，唔掂語音 history。
        g_llm->reset();
        g_kv_dirty = true;
    } else {
        // Voice chat: reuse prior KV via prompt_cache。同 MNN Chat 一樣累積成段對話；
        // 角色／thinking 改咗只 reset KV，記憶保留。max 為 0＝不限。
        if (g_history.empty()) {
            clearHistoryLocked(true);
        } else {
            bool stale = g_kv_dirty
                    || g_history_system != systemText || g_history_thinking != thinking;
            const size_t max = g_max_history_messages.load();
            if (max > 0 && g_history.size() > max) {
                g_history.erase(g_history.begin(), g_history.begin() + (g_history.size() - max));
                stale = true;
            }
            if (stale) g_llm->reset();
        }
        g_kv_dirty = false;
        g_history_system = systemText;
        g_history_thinking = thinking;
    }

    // MNN set_config deep-merges jinja.context and reapplies the chat template.
    // Templates without enable_thinking simply ignore it.
    g_llm->set_config(thinking
            ? "{\"jinja\":{\"context\":{\"enable_thinking\":true}}}"
            : "{\"jinja\":{\"context\":{\"enable_thinking\":false}}}");

    Sampling s;
    {
        std::lock_guard<std::mutex> samplingLock(g_sampling_mutex);
        s = g_sampling;
    }
    // 單次請求有帶（>=0）就蓋過 card 設定。
    const SamplerOverride sampling(g_llm, samplerJson(
            temperature >= 0 ? temperature : s.temperature,
            topP >= 0 ? topP : s.topP,
            topK >= 0 ? (int) topK : s.topK,
            s.minP,
            repetitionPenalty >= 0 ? repetitionPenalty : s.repetition));

    ChatMessages chat;
    chat.emplace_back("system", systemText);
    if (keep_history) {
        chat.insert(chat.end(), g_history.begin(), g_history.end());
    }
    chat.emplace_back("user", userText);
    if (keep_history && g_history.size() >= 2) {
        const size_t used = g_llm->tokenizer_encode(g_llm->apply_chat_template(chat)).size();
        if (used + limit > kContextTokens) {
            // 只留最後一對；連佢都太長就全部唔要。
            g_history.erase(g_history.begin(), g_history.end() - 2);
            if (g_llm->tokenizer_encode(g_history[0].second + g_history[1].second).size()
                    > kContextTokens / 4) {
                g_history.clear();
            }
            chat.clear();
            chat.emplace_back("system", systemText);
            chat.insert(chat.end(), g_history.begin(), g_history.end());
            chat.emplace_back("user", userText);
            g_llm->reset();
        }
    }
    if (thinking) {
        // Qwen3 / MiniCPM5 put the opening think tag in the generation prompt,
        // so the generated stream may start straight with reasoning text.
        const std::string prompt = g_llm->apply_chat_template(chat);
        const std::string open_tag = "\x3C" "think" "\x3E";
        const std::string close_tag = "\x3C" "/think" "\x3E";
        const size_t pos_open = prompt.rfind(open_tag);
        const size_t pos_close = prompt.rfind(close_tag);
        if (pos_open != std::string::npos
                && (pos_close == std::string::npos || pos_close < pos_open)) {
            g_last_prompt_opens_think.store(true);
        }
    }

    std::ostringstream os;
    g_llm->response(chat, &os, "", 0);  // prefill only (or delta prefill on prompt cache hit)

    const auto * ctx = g_llm->getContext();
    size_t sent = 0;
    const jmethodID onToken = sinkMethod(env, sink);
    emitDelta(env, sink, onToken, os.str(), sent);
    for (int i = 0; i < limit && !g_llm->stoped(); i++) {
        if (g_cancel.load()) {
            g_last_error = "cancelled";
            if (keep_history) {
                // 同 MNN Chat：保留已講出嘅部分。thinking 中途或者乜都未出就唔記今輪，
                // reset KV 令下一輪由保留落嚟嘅 history 重新 prefill。
                const std::string partial = os.str();
                if (!thinking && !partial.empty()) {
                    g_history.emplace_back("user", userText);
                    g_history.emplace_back("assistant", partial);
                    ChatMessages synced = chat;
                    synced.emplace_back("assistant", partial);
                    g_llm->syncPromptCache(synced);
                } else {
                    g_llm->reset();
                }
            }
            return nullptr;
        }
        if (ctx->status == LlmStatus::INTERNAL_ERROR) break;
        g_llm->generate(1);
        emitDelta(env, sink, onToken, os.str(), sent);
    }
    if (ctx->status == LlmStatus::INTERNAL_ERROR) {
        g_last_error = "MNN generation failed";
        clearHistoryLocked(true);
        return nullptr;
    }

    const long long promptMs = ctx->prefill_us / 1000;
    const long long generateMs = ctx->decode_us / 1000;
    char buf[256];
    std::snprintf(buf, sizeof(buf),
            "{\"promptTokens\":%d,\"tokens\":%d,\"promptMs\":%lld,"
            "\"generateMs\":%lld,\"elapsedMs\":%lld,\"tokensPerSec\":%.2f}",
            ctx->prompt_len, ctx->gen_seq_len, promptMs, generateMs, promptMs + generateMs,
            generateMs > 0 ? ctx->gen_seq_len * 1000.0 / generateMs : 0.0);
    g_last_stats = buf;

    const std::string rawReply = os.str();
    if (keep_history) {
        if (rawReply.empty()) {
            // 空回覆唔入 history；reset KV 避免同 cached text 唔一致。
            g_llm->reset();
        } else {
            g_history.emplace_back("user", userText);
            g_history.emplace_back("assistant", rawReply);
            // response(..., 0) 只 sync 到 prefill 為止嘅 prompt；external
            // generate(1) 完咗要再 sync，等 cached text 包含埋今次 assistant
            // 回覆（同 KV 入面實際 generated tokens 對齊），下一輪先有 cache hit。
            ChatMessages synced = chat;
            synced.emplace_back("assistant", rawReply);
            g_llm->syncPromptCache(synced);
        }
    }
    return utf8ToJstring(env, trimText(rawReply));
}
