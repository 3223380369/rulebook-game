package com.rulebook.game.native

import android.os.Process
import android.util.Log

/** llama.cpp JNI 绑定 —— 精确对齐 cpp/llama_bridge.cpp 的导出符号：
 *  C++ 侧函数名为 Java_com_rulebook_game_native_LlamaJni_*（v2.0 重构后包名带 native 段），
 *  产物库名为 librulebook_llama.so（见 cpp/CMakeLists.txt: add_library(rulebook_llama ...)）。 */
object LlamaJni {
    private const val TAG = "RulebookLlama"
    const val LIB_NAME = "rulebook_llama"

    @Volatile
    var loaded = false
        private set

    fun ensureLoaded(): Boolean {
        if (!loaded) {
            loaded = try {
                System.loadLibrary(LIB_NAME)
                true
            } catch (t: Throwable) {
                Log.e(TAG, "load lib$LIB_NAME failed", t)
                false
            }
        }
        return loaded
    }

    external fun nativeBackendInit()
    external fun nativeLoad(modelPath: String, nCtx: Int, nThreads: Int): Long   // 返回 Session 指针，0=失败
    external fun nativeGenerate(ptr: Long, sysPrompt: String, userPrompt: String, maxTokens: Int, temperature: Float): String
    external fun nativeLastStats(ptr: Long): LongArray  // [cached, prompt_n, gen_tokens, prefill_ms, decode_ms]
    external fun nativeCancel(ptr: Long)
    external fun nativeFree(ptr: Long)

    fun setThreadPriority() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE) } catch (_: Throwable) {}
    }
}
