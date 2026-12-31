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

    private const val MAX_RESIDENT = 2 // 大内存设备的同驻上限

    /** 读取 /proc/meminfo 中某项（单位 KB），不可用返回 -1 */
    private fun memInfoKb(key: String): Long = try {
        java.io.BufferedReader(java.io.FileReader("/proc/meminfo")).use { r ->
            r.lineSequence().firstOrNull { it.startsWith(key) }
                ?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull() ?: -1L
        }
    } catch (_: Throwable) { -1L }

    /** <7.2GB 内存的设备只允许 1 个模型常驻，≥7.2GB 允许 2 个 */
    private fun maxResident(): Int {
        val totalKb = memInfoKb("MemTotal:")
        if (totalKb <= 0) return MAX_RESIDENT
        return if (totalKb < 7200L * 1024L) 1 else MAX_RESIDENT
    }

    /** 可用内存（MB），不可用返回 -1 */
    private fun memAvailableMb(): Long {
        val kb = memInfoKb("MemAvailable:").takeIf { it > 0 } ?: memInfoKb("MemFree:")
        return if (kb > 0) kb / 1024L else -1L
    }

    // ggufFile -> Session 指针（0 = 未加载）
    private val sessions = ConcurrentHashMap<String, Long>()
    private val lastUsed = ConcurrentHashMap<String, Long>() // v2.0.5：LRU 依据

    @Volatile
    private var lastSpeedText: String = ""

    // 当前在推理线程上执行 nativeGenerate 的 Session 指针，供超时/销毁时下发取消
    @Volatile
    private var activeSessionPtr: Long = 0L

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
                activeSessionPtr = ptr
                try {
                    val out = LlamaJni.nativeGenerate(ptr, sysPrompt, userPrompt, maxTokens, 0.85f)
                    updateStats(ptr)
                    val cleaned = out.replace("<|im_end|>", "").replace("<|im_start|>", "").trim()
                    return@submit cleaned.ifEmpty { null }
                } finally {
                    activeSessionPtr = 0L
                }
            } catch (t: Throwable) {
                Log.e(TAG, "generate failed", t)
                null
            }
        }
        return try {
            // C++ 侧 90 秒 decode/prefill deadline；Java 层留 10 秒余量，超时显式取消在途生成
            future.get(100, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            val ptr = activeSessionPtr
            if (ptr != 0L) try { LlamaJni.nativeCancel(ptr) } catch (_: Throwable) {}
            Log.w(TAG, "generate timeout, cancelled session $ptr")
            null
        } catch (_: Exception) { null }
    }

    /** v2.0.5：LRU 内存保护——同驻会话超过 MAX_RESIDENT 时释放最久未用的模型 */
    private fun evictIfNeeded(keep: String) {
        val cap = maxResident()
        while (sessions.size >= cap) {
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

    /** 内存吃紧时释放除 keep 外的全部会话，返回释放数量 */
    private fun evictAllExcept(keep: String): Int {
        var n = 0
        for (e in sessions.entries.toList()) {
            if (e.key == keep || e.value == 0L) continue
            try { LlamaJni.nativeFree(e.value) } catch (_: Throwable) {}
            sessions.remove(e.key)
            n++
        }
        return n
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
        // 加载前做 MemAvailable 预检：权重约 1.15 倍 + 400MB 运行时余量；
        // 不足时先卸载其它常驻模型，仍不足则放弃加载（由离线人格兜底，绝不让进程 OOM）。
        val avail = memAvailableMb()
        if (avail > 0) {
            val needMb = (f.length() * 1.15 / 1048576.0).toLong() + 400L
            if (avail < needMb) {
                val freed = evictAllExcept(ggufName)
                val after = memAvailableMb()
                if (freed == 0 || (after > 0 && after < needMb)) {
                    Log.w(TAG, "MemAvailable ${after}MB < ${needMb}MB，跳过加载 $ggufName（离线人格兜底）")
                    return 0L
                }
            }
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
        if (level >= 10) { // TRIM_MEMORY_RUNNING_LOW 起就主动卸载，避免被系统 OOM 强杀
            // 1) 先通知 C++ 取消在途生成，让 decode/prefill 循环尽快退出
            val ptr = activeSessionPtr
            if (ptr != 0L) try { LlamaJni.nativeCancel(ptr) } catch (_: Throwable) {}
            // 2) free 投递到推理线程队列末尾：与 nativeGenerate 串行，避免 delete Session 后野指针访问
            executor.execute {
                for (p in sessions.values) {
                    if (p != 0L) try { LlamaJni.nativeFree(p) } catch (_: Throwable) {}
                }
                sessions.clear()
            }
        }
    }
}
