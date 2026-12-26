#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <string>
#include <vector>
#include <chrono>
#include "llama.h"
#include "common.h"

#define TAG "RulebookLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {
struct Session {
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    int n_ctx = 2048;
    std::vector<llama_token> kv_prompt;  // 已驻留在 KV 缓存中的提示词 token，用于前缀复用
    long last_cached = 0;
    long last_prompt_n = 0;
    long last_gen_tokens = 0;
    long last_prefill_ms = 0;
    long last_decode_ms = 0;
};

// 过滤非 BMP 的 4 字节 UTF-8 字符，避免 JNI NewStringUTF (Modified UTF-8) 出现乱码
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
        out.append(in, i, len);
        i += len;
    }
    return out;
}
}

extern "C" JNIEXPORT void JNICALL
Java_com_rulebook_game_LlamaJni_nativeBackendInit(JNIEnv*, jclass) {
    static bool inited = false;
    if (!inited) {
        llama_backend_init();
        inited = true;
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_rulebook_game_LlamaJni_nativeLoad(JNIEnv* env, jclass, jstring modelPath, jint nCtx, jint nThreads) {
    const char* path = env->GetStringUTFChars(modelPath, nullptr);
    LOGI("loading model: %s", path);
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    llama_model* model = llama_model_load_from_file(path, mp);
    env->ReleaseStringUTFChars(modelPath, path);
    if (!model) {
        LOGE("failed to load model");
        return 0;
    }
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = static_cast<uint32_t>(std::max(1024, nCtx));
    cp.n_threads = std::max(2, std::min(8, nThreads));
    cp.n_threads_batch = cp.n_threads;
    llama_context* ctx = llama_init_from_model(model, cp);
    if (!ctx) {
        llama_model_free(model);
        return 0;
    }
    auto* s = new Session();
    s->model = model;
    s->ctx = ctx;
    s->n_ctx = static_cast<int>(cp.n_ctx);
    return reinterpret_cast<jlong>(s);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_rulebook_game_LlamaJni_nativeGenerate(JNIEnv* env, jclass, jlong ptr, jstring prompt, jint maxTokens, jfloat temperature) {
    auto* s = reinterpret_cast<Session*>(ptr);
    if (!s || !s->ctx || !s->model) {
        return env->NewStringUTF("");
    }
    s->last_cached = 0; s->last_prompt_n = 0; s->last_gen_tokens = 0;
    s->last_prefill_ms = 0; s->last_decode_ms = 0;

    const char* cstr = env->GetStringUTFChars(prompt, nullptr);
    std::string text(cstr);
    env->ReleaseStringUTFChars(prompt, cstr);

    std::vector<llama_token> tokens = common_tokenize(s->ctx, text, true, true);
    if (tokens.empty()) return env->NewStringUTF("");

    const int n_ctx = s->n_ctx;
    if (static_cast<int>(tokens.size()) > n_ctx - 64) {
        int overflow = static_cast<int>(tokens.size()) - (n_ctx - 64);
        tokens.erase(tokens.begin(), tokens.begin() + overflow);
    }

    // 计算与上次提示词的最长公共前缀（LCP），只淘汰并预填充分歧后缀（借鉴 MobiInfer 前缀缓存复用）
    llama_pos pos_max = llama_kv_cache_seq_pos_max(s->ctx, 0);
    if (s->kv_prompt.empty() != (pos_max < 0) ||
        (!s->kv_prompt.empty() && pos_max != static_cast<llama_pos>(s->kv_prompt.size() - 1))) {
        llama_kv_cache_clear(s->ctx);
        s->kv_prompt.clear();
    }
    size_t lcp = 0;
    size_t min_sz = std::min(s->kv_prompt.size(), tokens.size());
    while (lcp < min_sz && s->kv_prompt[lcp] == tokens[lcp]) ++lcp;
    // 至少保留末尾 1 个 token 重新计算以拿到最新 logits
    if (lcp >= tokens.size()) lcp = tokens.size() - 1;
    if (lcp < s->kv_prompt.size()) {
        llama_kv_cache_seq_rm(s->ctx, 0, static_cast<llama_pos>(lcp), -1);
    }
    s->last_cached = static_cast<long>(lcp);
    s->last_prompt_n = static_cast<long>(tokens.size());

    int budget = std::max(16, std::min(static_cast<int>(maxTokens), n_ctx - static_cast<int>(tokens.size()) - 8));

    auto t_pre0 = std::chrono::steady_clock::now();
    int n_suffix = static_cast<int>(tokens.size()) - static_cast<int>(lcp);
    llama_batch batch = llama_batch_init(n_suffix + 4, 0, 1);
    for (int j = 0; j < n_suffix; ++j) {
        batch.token[j] = tokens[lcp + j];
        batch.pos[j] = static_cast<llama_pos>(lcp + j);
        batch.n_seq_id[j] = 1;
        batch.seq_id[j][0] = 0;
        batch.logits[j] = (j == n_suffix - 1) ? 1 : 0;
    }
    batch.n_tokens = n_suffix;
    if (llama_decode(s->ctx, batch) != 0) {
        LOGE("prompt decode failed");
        llama_batch_free(batch);
        llama_kv_cache_clear(s->ctx);
        s->kv_prompt.clear();
        return env->NewStringUTF("");
    }
    auto t_pre1 = std::chrono::steady_clock::now();
    s->last_prefill_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_pre1 - t_pre0).count();

    auto sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler* smpl = llama_sampler_chain_init(sparams);
    if (temperature < 0.05f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(std::min(1.3f, std::max(0.05f, temperature))));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    const llama_vocab* vocab = llama_model_get_vocab(s->model);
    std::string output;
    int n_cur = static_cast<int>(tokens.size());

    for (int step = 0; step < budget; ++step) {
        llama_token next = llama_sampler_sample(smpl, s->ctx, -1);
        if (llama_vocab_is_eog(vocab, next) || next == llama_vocab_eos(vocab)) {
            break;
        }
        std::string piece = common_token_to_piece(s->ctx, next, false);
        if (piece.find("<|im_") != std::string::npos || piece.find("<|endoftext|>") != std::string::npos) {
            break;
        }
        output += piece;
        s->last_gen_tokens++;

        if (step > 12 && (output.size() > static_cast<size_t>(maxTokens * 3))) {
            break;
        }

        common_batch_clear(batch);
        common_batch_add(batch, next, n_cur, {0}, true);
        ++n_cur;
        if (llama_decode(s->ctx, batch) != 0) {
            LOGE("decode failed at step %d", step);
            break;
        }
    }
    auto t_dec1 = std::chrono::steady_clock::now();
    s->last_decode_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_dec1 - t_pre1).count();

    llama_sampler_free(smpl);
    llama_batch_free(batch);
    // 淘汰生成的回答 token，保留提示词 KV 供下一轮复用
    llama_kv_cache_seq_rm(s->ctx, 0, static_cast<llama_pos>(tokens.size()), -1);
    s->kv_prompt = tokens;

    std::string clean = sanitize_for_jni(output);
    LOGI("generated chars=%zu cached_prefix=%ld/%ld prefill=%ldms decode=%ldms",
         clean.size(), s->last_cached, s->last_prompt_n, s->last_prefill_ms, s->last_decode_ms);
    return env->NewStringUTF(clean.c_str());
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_rulebook_game_LlamaJni_nativeLastStats(JNIEnv* env, jclass, jlong ptr) {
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
Java_com_rulebook_game_LlamaJni_nativeFree(JNIEnv*, jclass, jlong ptr) {
    auto* s = reinterpret_cast<Session*>(ptr);
    if (s) {
        if (s->ctx) llama_free(s->ctx);
        if (s->model) llama_model_free(s->model);
        delete s;
    }
}
