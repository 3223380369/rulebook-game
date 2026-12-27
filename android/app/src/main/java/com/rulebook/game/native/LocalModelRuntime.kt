package com.rulebook.game.native

import android.util.Log
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** 手机本机 llama.cpp 推理运行时（v2.0.1 修复）：
 *  - 修复①：加载正确的库名 rulebook_llama（CMake 产物 librulebook_llama.so）
 *  - 修复②：模型路径解析为绝对路径（files/models/<ggufFile>）后再交给 JNI
 *  - 修复③：会话指针（nativeLoad 返回 jlong）生命周期管理，替代旧的"按路径加载"假设
 *  - 保留 tokens/s 速度统计（数据来自 C++ nativeLastStats） */
object LocalModelRuntime {
    private const val TAG = "RulebookLlama"
    private val N_THREADS get() = com.rulebook.game.engine.Tunables.llamaThreads
    private val N_CTX get() = com.rulebook.game.engine.Tunables.llamaCtxSize

    @Volatile
    private var backendInited = false

    @Volatile
    private var modelsDir: File? = null

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "llama-infer").apply { priority = Thread.MAX_PRIORITY }
    }

    private const val MAX_RESIDENT = 2 // 同驻模型上限（3 个全驻留约需 4.6GB，超限 LRU 释放）

    // ggufFile -> Session 指针（0 = 未加载）
    private val sessions = ConcurrentHashMap<String, Long>()
    private val lastUsed = ConcurrentHashMap<String, Long>() // v2.0.5：LRU 依据

    @Volatile
    private var lastSpeedText: String = ""

    fun setModelsDir(dir: File) {
        modelsDir = dir
    }

    /** 把槽位里的 gguf 文件名解析成绝对路径 */
    private fun resolvePath(ggufName: String): String {
        val f = File(ggufName)
        return if (f.isAbsolute) f.absolutePath else (modelsDir?.let { File(it, ggufName) } ?: f).absolutePath
    }

    fun initBackend(): Boolean {
        if (!LlamaJni.ensureLoaded()) return false
        if (!backendInited) {
            try {
                LlamaJni.nativeBackendInit()
                backendInited = true
            } catch (t: Throwable) {
                Log.e(TAG, "backend init failed", t)
                return false
            }
        }
        return true
    }

    /** 阻塞式生成（单线程队列串行化；C++ 侧自动应用模型 chat template）。
     *  @return 生成的正文文本；null 表示引擎/模型不可用 */
    fun generateBlocking(ggufName: String, sysPrompt: String, userPrompt: String, maxTokens: Int): String? {
        if (!initBackend()) return null
        val future = executor.submit<String?> {
            LlamaJni.setThreadPriority()
            try {
                val ptr = ensureSession(ggufName)
                if (ptr == 0L) {
                    Log.e(TAG, "model session unavailable: $ggufName")
                    return@submit null
                }
                val out = LlamaJni.nativeGenerate(ptr, sysPrompt, userPrompt, maxTokens, 0.85f)
                updateStats(ptr)
                val cleaned = out.replace("<|im_end|>", "").replace("<|im_start|>", "").trim()
                cleaned.ifEmpty { null }
            } catch (t: Throwable) {
                Log.e(TAG, "generate failed", t)
                null
            }
        }
        return try { future.get() } catch (_: Exception) { null }
    }

    /** v2.0.5：LRU 内存保护——同驻会话超过 MAX_RESIDENT 时释放最久未用的模型 */
    private fun evictIfNeeded(keep: String) {
        while (sessions.size >= MAX_RESIDENT) {
            val victim = sessions.entries
                .filter { it.key != keep && it.value != 0L }
                .minByOrNull { lastUsed[it.key] ?: 0L } ?: break
            try {
                Log.i(TAG, "LRU evict model: ${victim.key}")
                LlamaJni.nativeFree(victim.value)
            } catch (_: Throwable) {}
            sessions.remove(victim.key)
        }
    }

    /** 加载（或复用）模型会话；返回指针，0 表示失败 */
    private fun ensureSession(ggufName: String): Long {
        sessions[ggufName]?.let { if (it != 0L) { lastUsed[ggufName] = System.nanoTime(); return it } }
        evictIfNeeded(ggufName)
        val path = resolvePath(ggufName)
        val f = File(path)
        if (!f.exists() || f.length() < 1024 * 1024) {
            Log.e(TAG, "model file missing or too small: $path")
            return 0L
        }
        return try {
            val ptr = LlamaJni.nativeLoad(path, N_CTX, N_THREADS)
            sessions[ggufName] = ptr
            lastUsed[ggufName] = System.nanoTime()
            Log.i(TAG, "model loaded ptr=$ptr: $path")
            ptr
        } catch (t: Throwable) {
            Log.e(TAG, "nativeLoad failed: $path", t)
            0L
        }
    }

    private fun updateStats(ptr: Long) {
        try {
            val s = LlamaJni.nativeLastStats(ptr)
            if (s != null && s.size >= 5) {
                val genTokens = s[2]
                val decodeMs = s[4]
                if (decodeMs > 0 && genTokens > 0) {
                    val tps = genTokens * 1000.0 / decodeMs
                    lastSpeedText = "%.1f tokens/s（生成 %d tokens / %d ms，prompt %d tokens，KV 命中 %d）"
                        .format(tps, genTokens, decodeMs, s[1], s[0])
                }
            }
        } catch (_: Throwable) {}
    }

    fun isModelReady(ggufName: String): Boolean = (sessions[ggufName] ?: 0L) != 0L && backendInited

    fun getLastSpeedText(): String = lastSpeedText

    fun onTrimMemory(level: Int) {
        if (level >= 15) { // TRIM_MEMORY_COMPLETE
            for (ptr in sessions.values) {
                if (ptr != 0L) try { LlamaJni.nativeFree(ptr) } catch (_: Throwable) {}
            }
            sessions.clear()
        }
    }
}
