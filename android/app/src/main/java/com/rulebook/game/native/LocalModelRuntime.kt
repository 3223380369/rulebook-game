package com.rulebook.game.native

import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** 手机本机 llama.cpp 推理运行时（Kotlin 重写自 LocalModelRuntime.java）：
 *  - 单线程推理队列（llama.cpp 上下文不可并发）
 *  - 模型生命周期：未下载 → 已下载 → 已加载
 *  - tokens/s 速度统计（借鉴 PocketPal benchmarkStore）
 */
object LocalModelRuntime {
    private const val TAG = "RulebookLlama"
    private const val N_THREADS = 4
    private const val N_CTX = 4096

    @Volatile
    private var backendInited = false

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "llama-infer").apply { priority = Thread.MAX_PRIORITY }
    }

    // 已加载模型缓存: ggufFile -> true
    private val loadedModels = ConcurrentHashMap<String, Boolean>()
    private val speedStats = ConcurrentHashMap<String, String>()

    fun initBackend(): Boolean {
        if (!LlamaJni.ensureLoaded()) return false
        if (!backendInited) {
            try {
                LlamaJni.nativeBackendInit(N_THREADS)
                backendInited = true
            } catch (t: Throwable) {
                Log.e(TAG, "backend init failed", t)
                return false
            }
        }
        return true
    }

    /** 阻塞式生成（内部经单线程队列串行化；返回 null 表示失败） */
    fun generateBlocking(ggufFile: String, prompt: String, maxTokens: Int): String? {
        if (!initBackend()) return null
        val future = executor.submit<String> {
            LlamaJni.setThreadPriority()
            val t0 = System.currentTimeMillis()
            try {
                if (!ensureLoaded(ggufFile)) return@submit null
                val out = LlamaJni.nativeGenerate(ggufFile, prompt, maxTokens, System.nanoTime())
                val ms = System.currentTimeMillis() - t0
                if (ms > 0) {
                    val tps = out.length.toDouble() / 1.8 / (ms / 1000.0) // 粗略 tokens/s（中文≈1.8字符/token）
                    speedStats[ggufFile] = "%.1f tokens/s（%d 字符 / %dms）".format(tps, out.length, ms)
                }
                out
            } catch (t: Throwable) {
                Log.e(TAG, "generate failed", t)
                null
            }
        }
        return try { future.get() } catch (_: Exception) { null }
    }

    private fun ensureLoaded(ggufFile: String): Boolean {
        if (loadedModels[ggufFile] == true) return true
        return try {
            val ok = LlamaJni.nativeLoadModel(ggufFile, N_CTX, N_THREADS)
            loadedModels[ggufFile] = ok
            ok
        } catch (t: Throwable) {
            Log.e(TAG, "load model failed: $ggufFile", t)
            false
        }
    }

    fun isModelReady(ggufFile: String): Boolean = loadedModels[ggufFile] == true && backendInited

    fun getLastSpeedText(): String = speedStats.values.lastOrNull() ?: ""

    fun onTrimMemory(level: Int) {
        if (level >= 15) { // TRIM_MEMORY_COMPLETE
            for (f in loadedModels.keys) {
                try { LlamaJni.nativeFree(f) } catch (_: Throwable) {}
            }
            loadedModels.clear()
            try { LlamaJni.nativeBackendFree() } catch (_: Throwable) {}
            backendInited = false
        }
    }
}
