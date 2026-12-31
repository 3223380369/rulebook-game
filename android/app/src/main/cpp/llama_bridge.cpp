#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <string>
#include <vector>
#include "llama.h"
#include "common.h"
#include "chat-template.hpp"

#define TAG "RulebookLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct Session {
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    common_chat_templates chat_tmpl{};
    int n_ctx = 2048;
    std::vector<llama_token> kv_prompt;  // 已驻留在 KV 缓存中的提示词 token，用于前缀复用
    bool kv_valid = false;               // KV 是否与 kv_prompt 完全一致（由本 Session 独占维护）
    std::atomic<bool> cancel{false};
    long last_cached = 0;
    long last_prompt_n = 0;
    long last_gen_tokens = 0;
    long last_prefill_ms = 0;
    long last_decode_ms = 0;
};

// 过滤非 BMP 的 4 字节 UTF-8 字符与控制字符，避免 JNI NewStringUTF (Modified UTF-8) 出现乱码
std::string sanitize_for_jni(const std::string& in) {
    std::string out;
    out.reserve(in.size());
    for (size_t i = 0; i < in.size();) {
        unsigned char c = static_cast<unsigned char>(in[i]);
        size_t len = 1;
        if ((c & 0xE0) == 0xC0) len = 2;
        else if ((c & 0xF0) == 0xE0) len = 3;
        else if ((c & 0xF8) == 0xF0) len = 4;
        if (len == 4 || i + len > in.size()) {
            i += len;
            continue;
        }
        if (len == 1 && c < 0x20 && c != '\n' && c != '\t') {
            ++i;
            continue;
        }
        out.append(in, i, len);
        i += len;
    }
    return out;
}

std::string build_chat_prompt(Session* s, const std::string& sys, const std::string& user) {
    std::vector<common_chat_msg> msgs;
    if (!sys.empty()) {
        common_chat_msg m; m.role = "system"; m.content = sys;
        msgs.push_back(m);
    }
    common_chat_msg u; u.role = "user"; u.content = user;
    msgs.push_back(u);
    try {
        if (s->chat_tmpl.template_default) {
            std::string out = common_chat_apply_template(*s->chat_tmpl.template_default, msgs, true, true);
            if (!out.empty()) return out;
        }
    } catch (const std::exception& e) {
        LOGE("chat template apply failed, fallback to chatml: %s", e.what());
    } catch (...) {
        LOGE("chat template apply unknown error, fallback to chatml");
    }
    std::string prompt;
    if (!sys.empty()) prompt += "<|im_start|>system\n" + sys + "<|im_end|>\n";
    prompt += "<|im_start|>user\n" + user + "<|im_end|>\n<|im_start|>assistant\n";
    return prompt;
}

}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_rulebook_game_native_LlamaJni_nativeBackendInit(JNIEnv*, jclass) {
    static std::atomic<bool> inited{false};
    bool expected = false;
    if (inited.compare_exchange_strong(expected, true)) {
        llama_backend_init();
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_rulebook_game_native_LlamaJni_nativeLoad(JNIEnv* env, jclass, jstring modelPath, jint nCtx, jint nThreads) {
    const char* path = env->GetStringUTFChars(modelPath, nullptr);
    LOGI("loading model: %s", path);
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    mp.use_mmap = true;
    mp.use_mlock = false;
    llama_model* model = llama_model_load_from_file(path, mp);
    env->ReleaseStringUTFChars(modelPath, path);
    if (!model) {
        LOGE("failed to load model");
        return 0;
    }

    auto make_ctx = [&](bool quant_kv) -> llama_context* {
        llama_context_params cp = llama_context_default_params();
        cp.n_ctx = static_cast<uint32_t>(std::max(1024, nCtx));
        cp.n_batch = 512;
        cp.n_ubatch = 512;
        cp.n_threads = std::max(2, std::min(8, nThreads));
        cp.n_threads_batch = cp.n_threads;
        cp.no_perf = false;
        if (quant_kv) {
            // 借鉴 MobiInfer：Q8_0 KV 缓存配合 Flash Attention，KV 内存占用减半
            cp.flash_attn = true;
            cp.type_k = GGML_TYPE_Q8_0;
            cp.type_v = GGML_TYPE_Q8_0;
        } else {
            cp.flash_attn = false;
            cp.type_k = GGML_TYPE_F16;
            cp.type_v = GGML_TYPE_F16;
        }
        return llama_init_from_model(model, cp);
    };

    llama_context* ctx = make_ctx(true);
    if (!ctx) {
        LOGI("Q8_0 KV + flash_attn context init failed, fallback to F16 KV");
        ctx = make_ctx(false);
    }
    if (!ctx) {
        llama_model_free(model);
        return 0;
    }

    auto* s = new Session();
    s->model = model;
    s->ctx = ctx;
    try {
        s->chat_tmpl = common_chat_templates_from_model(model, "");
    } catch (...) {
        s->chat_tmpl = common_chat_templates{};
    }
    s->n_ctx = static_cast<int>(llama_n_ctx(ctx));
    return reinterpret_cast<jlong>(s);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_rulebook_game_native_LlamaJni_nativeGenerate(
        JNIEnv* env, jclass, jlong ptr, jstring sysPrompt, jstring userPrompt,
        jint maxTokens, jfloat temperature) {
    auto* s = reinterpret_cast<Session*>(ptr);
    if (!s || !s->ctx || !s->model) {
        return env->NewStringUTF("");
    }
    s->cancel.store(false);
    s->last_cached = 0; s->last_prompt_n = 0; s->last_gen_tokens = 0;
    s->last_prefill_ms = 0; s->last_decode_ms = 0;

    const char* scstr = env->GetStringUTFChars(sysPrompt, nullptr);
    std::string sys(scstr ? scstr : "");
    env->ReleaseStringUTFChars(sysPrompt, scstr);
    const char* ucstr = env->GetStringUTFChars(userPrompt, nullptr);
    std::string user(ucstr ? ucstr : "");
    env->ReleaseStringUTFChars(userPrompt, ucstr);

    std::string formatted = build_chat_prompt(s, sys, user);
    std::vector<llama_token> tokens = common_tokenize(s->ctx, formatted, false, true);
    if (tokens.empty()) return env->NewStringUTF("");

    const int n_ctx = s->n_ctx;
    const int budget = std::max(16, std::min(static_cast<int>(maxTokens), n_ctx / 2));
    int max_keep = std::max(256, n_ctx - budget - 48);
    // 保护 system 人格/规则：超限时丢弃中段早期上下文，保留开头（system 规则）与结尾（最新处境+生成头）
    if (static_cast<int>(tokens.size()) > max_keep) {
        size_t over = tokens.size() - static_cast<size_t>(max_keep);
        size_t drop_start = std::min(tokens.size() / 4, static_cast<size_t>(max_keep / 3));
        if (drop_start + over > tokens.size() - 16) {
            drop_start = tokens.size() - over - 16;
        }
        tokens.erase(tokens.begin() + drop_start, tokens.begin() + drop_start + over);
    }

    if (!s->kv_valid) {
        llama_kv_cache_clear(s->ctx);
        s->kv_prompt.clear();
    }
    size_t lcp = 0;
    size_t min_sz = std::min(s->kv_prompt.size(), tokens.size());
    while (lcp < min_sz && s->kv_prompt[lcp] == tokens[lcp]) ++lcp;
    // 至少保留末尾 1 个 token 重新计算以拿到最新 logits
    if (lcp >= tokens.size()) lcp = tokens.size() - 1;

    bool kv_ok = true;
    if (lcp < s->kv_prompt.size()) {
        kv_ok = llama_kv_cache_seq_rm(s->ctx, 0, static_cast<llama_pos>(lcp), -1);
        if (!kv_ok) {
            llama_kv_cache_clear(s->ctx);
            lcp = 0;
            s->kv_prompt.clear();
        }
    }
    s->last_cached = static_cast<long>(lcp);
    s->last_prompt_n = static_cast<long>(tokens.size());

    int n_suffix = static_cast<int>(tokens.size()) - static_cast<int>(lcp);
    llama_batch batch = llama_batch_init(512, 0, 1);

    auto t_pre0 = std::chrono::steady_clock::now();
    int done = 0;
    while (done < n_suffix) {
        int chunk = std::min(512, n_suffix - done);
        common_batch_clear(batch);
        for (int j = 0; j < chunk; ++j) {
            int idx = static_cast<int>(lcp) + done + j;
            batch.token[j] = tokens[idx];
            batch.pos[j] = static_cast<llama_pos>(idx);
            batch.n_seq_id[j] = 1;
            batch.seq_id[j][0] = 0;
            batch.logits[j] = (j == chunk - 1) ? 1 : 0;
        }
        batch.n_tokens = chunk;
        if (llama_decode(s->ctx, batch) != 0) {
            LOGE("prompt decode failed at offset %d", done);
            llama_kv_cache_clear(s->ctx);
            s->kv_prompt.clear();
            s->kv_valid = false;
            llama_batch_free(batch);
            return env->NewStringUTF("");
        }
        done += chunk;
        bool deadline = std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::steady_clock::now() - t_pre0).count() > 90000;
        if (s->cancel.load() || deadline) {  // 与 decode 同样的兜底：取消/超时即整条放弃，不拿残缺 KV 继续采样
            LOGI("prefill aborted (cancel=%d deadline=%d)", s->cancel.load() ? 1 : 0, deadline ? 1 : 0);
            llama_kv_cache_clear(s->ctx);
            s->kv_prompt.clear();
            s->kv_valid = false;
            llama_batch_free(batch);
            return env->NewStringUTF("");
        }
    }
    auto t_pre1 = std::chrono::steady_clock::now();
    s->last_prefill_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_pre1 - t_pre0).count();

    auto sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler* smpl = llama_sampler_chain_init(sparams);
    if (temperature < 0.05f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        // 借鉴 PocketPal 默认采样链：惩罚重复 → top_k → top_p → 温度 → 随机种子（避免固定种子每次同一回答）
        llama_sampler_chain_add(smpl, llama_sampler_init_penalties(64, 1.15f, 0.0f, 0.05f));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.9f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(std::min(1.3f, std::max(0.05f, temperature))));
        uint32_t seed = static_cast<uint32_t>(
            std::chrono::high_resolution_clock::now().time_since_epoch().count() & 0xFFFFFFFFu);
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(seed));
    }

    const llama_vocab* vocab = llama_model_get_vocab(s->model);
    std::string output;
    int n_cur = static_cast<int>(tokens.size());
    const auto t_gen_start = std::chrono::steady_clock::now();

    for (int step = 0; step < budget; ++step) {
        if (s->cancel.load()) break;
        llama_token next = llama_sampler_sample(smpl, s->ctx, -1);
        if (llama_vocab_is_eog(vocab, next) || next == llama_vocab_eos(vocab)) {
            break;
        }
        std::string piece = common_token_to_piece(s->ctx, next, false);
        if (piece.find("<|im_") != std::string::npos || piece.find("<|endoftext|>") != std::string::npos ||
            piece.find("<|eot_id|>") != std::string::npos || piece.find("<end_of_turn>") != std::string::npos) {
            break;
        }
        output += piece;
        s->last_gen_tokens++;

        common_batch_clear(batch);
        common_batch_add(batch, next, n_cur, {0}, true);
        ++n_cur;
        if (llama_decode(s->ctx, batch) != 0) {
            LOGE("decode failed at step %d", step);
            break;
        }
        // 单条回复最多 90 秒兜底（防低端机卡死在一条 NPC 发言上）
        if (step % 8 == 7) {
            auto now = std::chrono::steady_clock::now();
            if (std::chrono::duration_cast<std::chrono::milliseconds>(now - t_gen_start).count() > 90000) {
                LOGI("decode deadline hit, stop early");
                break;
            }
        }
    }
    auto t_dec1 = std::chrono::steady_clock::now();
    s->last_decode_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_dec1 - t_pre1).count();

    llama_sampler_free(smpl);
    llama_batch_free(batch);
    // 淘汰生成的回答 token，保留提示词 KV 供下一轮复用
    if (llama_kv_cache_seq_rm(s->ctx, 0, static_cast<llama_pos>(tokens.size()), -1)) {
        s->kv_prompt = tokens;
        s->kv_valid = true;
    } else {
        llama_kv_cache_clear(s->ctx);
        s->kv_prompt.clear();
        s->kv_valid = false;
    }

    std::string clean = sanitize_for_jni(output);
    LOGI("generated chars=%zu cached_prefix=%ld/%ld prefill=%ldms decode=%ldms",
         clean.size(), s->last_cached, s->last_prompt_n, s->last_prefill_ms, s->last_decode_ms);
    return env->NewStringUTF(clean.c_str());
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_rulebook_game_native_LlamaJni_nativeLastStats(JNIEnv* env, jclass, jlong ptr) {
    jlong arr[5] = {0, 0, 0, 0, 0};
    auto* s = reinterpret_cast<Session*>(ptr);
    if (s) {
        arr[0] = s->last_cached; arr[1] = s->last_prompt_n; arr[2] = s->last_gen_tokens;
        arr[3] = s->last_prefill_ms; arr[4] = s->last_decode_ms;
    }
    jlongArray res = env->NewLongArray(5);
    if (res) env->SetLongArrayRegion(res, 0, 5, arr);
    return res;
}

extern "C" JNIEXPORT void JNICALL
Java_com_rulebook_game_native_LlamaJni_nativeCancel(JNIEnv*, jclass, jlong ptr) {
    auto* s = reinterpret_cast<Session*>(ptr);
    if (s) s->cancel.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_com_rulebook_game_native_LlamaJni_nativeFree(JNIEnv*, jclass, jlong ptr) {
    auto* s = reinterpret_cast<Session*>(ptr);
    if (s) {
        s->cancel.store(true);
        if (s->ctx) llama_free(s->ctx);
        if (s->model) llama_model_free(s->model);
        delete s;
    }
}
