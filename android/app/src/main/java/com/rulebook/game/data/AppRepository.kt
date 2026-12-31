package com.rulebook.game.data

import android.content.Context
import com.rulebook.game.ai.Director
import com.rulebook.game.llm.ProbeResult
import com.rulebook.game.llm.SlotConfig
import com.rulebook.game.engine.GameEngine
import com.rulebook.game.engine.PublicState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** 全局仓库单例：配置、游戏注册表、模型面板状态（进程内替代 android_server.py 的 REST API 层） */
class AppRepository private constructor(context: Context) {
    val appContext: Context = context.applicationContext
    val filesDir: File = context.filesDir
    val modelsDir: File = File(filesDir, "models").apply { mkdirs() }
    val userCfgFile: File = File(filesDir, "user_models_config.json")
    val factoryCfgFile: File = File(filesDir, "default_models_config.json")
    val wwwDir: File = File(filesDir, "www")

    val config = AppConfig()
    val director: Director by lazy { Director(config) }

    // ---------- 游戏注册表 ----------
    private val games = LinkedHashMap<String, GameEngine>()
    private val gameMutex = Mutex()
    var currentGameId: String? = null
        private set

    // ---------- 下载任务 ----------
    private val tasks = LinkedHashMap<String, DownloadTask>()
    private val _tasksTick = MutableStateFlow(0L)   // UI 轮询触发器
    val tasksTick: StateFlow<Long> = _tasksTick

    @Volatile var lastModelPanelError: String? = null

    fun init() {
        modelsDir.mkdirs()
        com.rulebook.game.native.LocalModelRuntime.setModelsDir(modelsDir) // v2.0.1：注入模型目录供 JNI 解析绝对路径
        com.rulebook.game.engine.Tunables.adaptToDevice(DeviceProfile.detect(appContext).ramGb) // v2.0.2：上下文按内存自适应
        copyFactoryConfigIfNeeded()
        config.load(userCfgFile, factoryCfgFile, modelsDir, PhoneCatalog.DEFAULT_GGUF_MAP)
        modelsJsonActive(true)
    }

    private fun copyFactoryConfigIfNeeded() {
        if (factoryCfgFile.exists()) return
        try {
            appContext.assets.open("models_config.json").use { ins ->
                factoryCfgFile.outputStream().use { ins.copyTo(it) }
            }
        } catch (_: Exception) { /* 无出厂配置则用内置默认 */ }
    }

    fun modelsJsonActive(active: Boolean) { config.modelsJsonActive = active }

    fun saveConfig() = config.save(userCfgFile)

    // ---------- 游戏 ----------
    /** v2.0.4：由执笔人动态生成剧本（LLM 真随机 / 程序化锻造兜底） */
    suspend fun forgeScenario(seed: Long): com.rulebook.game.ai.Scriptwriter.BuiltScenario =
        com.rulebook.game.ai.Scriptwriter.forge(this, seed)

    // ---------- v2.0.9：战绩闭环 + 战报留档 ----------
    private val statsFile: File get() = File(filesDir, "stats.json")
    private val reportsDir: File get() = File(filesDir, "battle_reports").apply { mkdirs() }

    /** 一局终局后调用：累计战绩 + 落盘战报。执笔人下一局会读到这份战绩调整杀心。 */
    fun recordResult(win: Boolean, title: String, report: String, scriptSource: String?) {
        try {
            val json = if (statsFile.exists()) {
                try { org.json.JSONObject(statsFile.readText()) } catch (_: Exception) { org.json.JSONObject() }
            } else org.json.JSONObject()
            val wins = json.optInt("wins", 0) + if (win) 1 else 0
            val losses = json.optInt("losses", 0) + if (win) 0 else 1
            json.put("wins", wins).put("losses", losses)
            json.put("last_title", title).put("last_win", win)
            json.put("updated_at", System.currentTimeMillis())
            statsFile.writeText(json.toString(2))
            val f = File(reportsDir, "battle_${System.currentTimeMillis()}.txt")
            f.writeText(report)
            while (reportsDir.listFiles()?.size ?: 0 > 20) {
                reportsDir.listFiles()?.minByOrNull { it.name }?.delete()
            }
        } catch (_: Throwable) {}
    }

    /** v2.0.10：战报档案列表（最近 n 份，倒序：文件名 to 全文） */
    fun recentReports(n: Int = 5): List<Pair<String, String>> {
        return try {
            reportsDir.listFiles()
                ?.filter { it.isFile && it.name.startsWith("battle_") }
                ?.sortedByDescending { it.name }
                ?.take(n)
                ?.map { it.name.removePrefix("battle_").removeSuffix(".txt") to it.readText() }
                ?: emptyList()
        } catch (_: Throwable) { emptyList() }
    }

    /** v2.2.3：执笔人杀意等级（0=未知 1=试探 2=猎手 3=嗜血）——随玩家连胜递增 */
    data class KillIntent(val level: Int, val title: String, val quote: String)

    fun killIntent(): KillIntent {
        return try {
            if (!statsFile.exists()) return KillIntent(0, "未知", "它还没看清你的脸。")
            val json = org.json.JSONObject(statsFile.readText())
            val wins = json.optInt("wins", 0)
            val losses = json.optInt("losses", 0)
            val streak = wins - losses
            when {
                wins + losses == 0 -> KillIntent(0, "未知", "它还没看清你的脸。")
                streak >= 2 -> KillIntent(3, "嗜血", "它开始享受这场游戏——每一夜都写得更狠。")
                streak >= 1 -> KillIntent(2, "猎手", "它已记住你的脸，正把上次的疏漏一处处堵死。")
                else -> KillIntent(1, "试探", "它暂时占优，但也在警惕你的成长。")
            }
        } catch (_: Throwable) { KillIntent(0, "未知", "它还没看清你的脸。") }
    }

    /** 给执笔人的战绩上下文（难度自适应的依据） */
    fun statsContext(): String {
        return try {
            if (!statsFile.exists()) return "（这是你的第一次狩猎，尚无战绩记录。）"
            val json = org.json.JSONObject(statsFile.readText())
            val wins = json.optInt("wins", 0)
            val losses = json.optInt("losses", 0)
            val last = json.optString("last_title", "")
            if (wins + losses == 0) return "（尚无有效战绩。）"
            "玩家战绩：${wins} 胜 ${losses} 负，上一局结局「$last」。" +
                if (wins > losses) "上一批猎物逃出去了——这次写得更隐蔽、更致命，堵住上次的疏漏。" else "你成功了，但猎物们开始学习——这次务必换一套新的花招。"
        } catch (_: Throwable) { "（战绩读取失败，按常规狩猎处理。）" }
    }

    fun newGame(req: Map<String, Any?>, seed: Long? = null): GameEngine {
        val g = GameEngine(req, director, seed)
        synchronized(games) {
            games[g.id] = g
            if (games.size > 20) {
                val oldest = games.keys.first()
                games.remove(oldest)
            }
        }
        currentGameId = g.id
        return g
    }

    fun game(id: String?): GameEngine? = games[id ?: currentGameId]

    suspend fun handleAction(gameId: String?, act: com.rulebook.game.engine.Action): PublicState {
        val g = game(gameId) ?: throw com.rulebook.game.engine.GameException("游戏不存在")
        return gameMutex.withLock { g.handle(act) }
    }

    // ---------- 模型面板 ----------
    data class DownloadedModel(val name: String, val mb: Long)

    fun downloadedModels(): List<DownloadedModel> =
        modelsDir.listFiles()?.filter { it.isFile && it.name.endsWith(".gguf") && it.length() > 1024 * 1024 }
            ?.map { DownloadedModel(it.name, it.length() / 1048576) }?.sortedBy { it.name } ?: emptyList()

    fun freeGb(): Double = try {
        StatFsCompat(modelsDir)
    } catch (_: Exception) { -1.0 }

    private fun StatFsCompat(dir: File): Double = try {
        android.os.StatFs(dir.absolutePath).availableBytes / (1024.0 * 1024 * 1024)
    } catch (_: Exception) { -1.0 }

    fun allGgufNames(): List<String> =
        (downloadedModels().map { it.name } + PhoneCatalog.ITEMS.map { it.ggufFile }).distinct()

    suspend fun probeAll(): Map<String, ProbeResult> = coroutineScope {
        config.snapshot().map { (slot, sc) ->
            async(Dispatchers.IO) { slot to com.rulebook.game.llm.Providers.probe(sc) }
        }.awaitAll().toMap()
    }

    fun addTask(t: DownloadTask) {
        synchronized(tasks) {
            tasks[t.id] = t
            while (tasks.size > 10) tasks.remove(tasks.keys.first())
        }
        _tasksTick.value = System.currentTimeMillis()
    }

    fun activeTasks(): List<DownloadTask> = synchronized(tasks) {
        tasks.values.sortedByDescending { it.startedAt }
    }

    fun setupDownload(mode: String, provider: String, selectedFiles: List<String>?) {
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            try {
                ModelDownloader.download(appContext, this@AppRepository, mode, provider, selectedFiles)
            } catch (e: Exception) {
                lastModelPanelError = e.message
            }
            _tasksTick.value = System.currentTimeMillis()
        }
    }

    fun importGguf(dest: File, name: String): Boolean {
        return try {
            val target = File(modelsDir, name)
            dest.copyTo(target, overwrite = true)
            // v2.3.10 核心修复：导入即自动接入——把所有离线人格槽位绑定到刚导入的模型
            // （旧版只复制文件不绑定，导致"导入了模型但游戏全程没用上"）
            var bound = 0
            config.withSlots { m ->
                for ((k, v) in m) {
                    if (v.provider == "mock") {
                        m[k] = v.copy(provider = "android_local", ggufFile = name, model = name.removeSuffix(".gguf"))
                        bound++
                    }
                }
            }
            if (bound > 0) saveConfig()
            _tasksTick.value = System.currentTimeMillis()
            true
        } catch (_: Exception) { false }
    }

    /** v2.3.10：开局兜底自动绑定——本地有模型但全部槽位仍是离线人格时，自动接入（避免用户忘了绑定） */
    fun autoBindIfUnbound(): String? {
        val models = downloadedModels()
        if (models.isEmpty()) return null
        if (!config.snapshot().all { it.second.provider == "mock" }) return null
        val biggest = models.maxByOrNull { it.mb }?.name ?: return null
        config.withSlots { m ->
            for ((k, v) in m) {
                m[k] = v.copy(provider = "android_local", ggufFile = biggest, model = biggest.removeSuffix(".gguf"))
            }
        }
        saveConfig()
        return biggest
    }

    fun engineOverview(): String {
        val downloaded = downloadedModels().joinToString("、") { "${it.name}（${it.mb}MB）" }
            .ifEmpty { "尚未下载模型（可点「本地模型部署」一键下载 Qwen 小模型）" }
        val free = freeGb().let { if (it >= 0) " · 剩余存储 ${"%.1f".format(it)}GB" else "" }
        val speed = com.rulebook.game.native.LocalModelRuntime.getLastSpeedText()
        return "当前运行时：手机本机 llama.cpp 原生引擎（Q8_0 内核 + JVM 会话管理）。已下载模型：$downloaded$free" +
            (if (speed.isNotEmpty()) "\n最近推理速度：$speed" else "")
    }

    companion object {
        @Volatile private var instance: AppRepository? = null
        fun get(context: Context): AppRepository =
            instance ?: synchronized(this) {
                instance ?: AppRepository(context.applicationContext).also {
                    it.init()
                    instance = it
                }
            }
    }
}
