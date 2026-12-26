package com.rulebook.game.native

import android.os.Process
import android.util.Log

/** llama.cpp JNI 绑定（对应原 Java 版 LlamaJni，保留同一 C++ 桥 llama_bridge.cpp） */
object LlamaJni {
    private const val TAG = "RulebookLlama"
    @Volatile
    var loaded = false
        private set

    fun ensureLoaded(): Boolean {
        if (!loaded) {
            loaded = try {
                System.loadLibrary("llama_bridge")
                true
            } catch (t: Throwable) {
                Log.e(TAG, "load libllama_bridge failed", t)
                false
            }
        }
        return loaded
    }

    external fun nativeBackendInit(nThreads: Int)
    external fun nativeLoadModel(path: String, nCtx: Int, nThreads: Int): Boolean
    external fun nativeGenerate(path: String, prompt: String, maxTokens: Int, seed: Long): String
    external fun nativeIsModelLoaded(path: String): Boolean
    external fun nativeFree(path: String)
    external fun nativeBackendFree()

    fun setThreadPriority() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE) } catch (_: Throwable) {}
    }
}
