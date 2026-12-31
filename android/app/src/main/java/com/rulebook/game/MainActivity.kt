package com.rulebook.game

import android.content.Intent
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import com.rulebook.game.ai.AutoPilot
import com.rulebook.game.data.AppRepository
import com.rulebook.game.engine.GameException
import com.rulebook.game.engine.PublicState
import com.rulebook.game.ui.GameScreen
import com.rulebook.game.ui.LaunchScreen
import com.rulebook.game.ui.LobbyScreen
import com.rulebook.game.ui.ModelPanelScreen
import com.rulebook.game.ui.RulebookTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** 《诡夜守则》v2.0 原生入口：单 Activity + Jetpack Compose 全原生 UI */
class MainActivity : ComponentActivity() {

    private var screen by mutableStateOf("launch")   // launch | lobby | game | modelPanel
    private var gameState by mutableStateOf<PublicState?>(null)
    private var busy by mutableStateOf(false)
    private var actionError by mutableStateOf<String?>(null)
    private var ttsEnabled by mutableStateOf(false)
    private var autoState by mutableStateOf<String?>(null)
    private var pilot: AutoPilot? = null
    private val recordedGames = mutableSetOf<String>() // v2.0.9：终局只记录一次

    private var pendingGameId: String? = null
    private var tts: android.speech.tts.TextToSpeech? = null
    private var ttsReady = false
    private var spokenLogCount = 0

    private val importGgufLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        var name = "imported_${System.currentTimeMillis()}.gguf"
                        contentResolver.query(uri, null, null, null, null)?.use { c ->
                            if (c.moveToFirst()) {
                                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (idx >= 0) c.getString(idx)?.trim()?.takeIf { it.isNotEmpty() }?.let { name = it }
                            }
                        }
                        if (!name.lowercase().endsWith(".gguf")) name += ".gguf"
                        val repo = AppRepository.get(this@MainActivity)
                        val tmp = File(repo.filesDir, "import_tmp")
                        contentResolver.openInputStream(uri)?.use { ins ->
                            tmp.outputStream().use { ins.copyTo(it) }
                        } ?: throw IllegalStateException("无法读取所选文件")
                        val head = tmp.inputStream().use { it.readNBytes(4) }
                        if (!(head[0] == 'G'.code.toByte() && head[1] == 'G'.code.toByte() &&
                                head[2] == 'U'.code.toByte() && head[3] == 'F'.code.toByte())) {
                            tmp.delete()
                            throw IllegalArgumentException("所选文件不是有效的 GGUF 模型文件（缺少 GGUF 文件头）")
                        }
                        val ok = repo.importGguf(tmp, name)
                        tmp.delete()
                        runOnUiThread {
                            android.widget.Toast.makeText(this@MainActivity,
                                if (ok) "已导入模型：$name，到「本地模型部署」面板为角色绑定" else "导入失败",
                                android.widget.Toast.LENGTH_LONG).show()
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            android.widget.Toast.makeText(this@MainActivity,
                                "导入失败：${e.message}", android.widget.Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashGuard.install(this)
        AppRepository.get(this)
        initTts()
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } catch (_: Throwable) {}
        setContent {
            RulebookTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = com.rulebook.game.ui.AppColors.bg) {
                    when (screen) {
                        "lobby" -> LobbyScreen(
                            onStart = { sc, rules, replace, corruption, nights, difficulty, autoMode, narrative, gm ->
                                startGame(sc, rules, replace, corruption, nights, difficulty, autoMode, narrative, gm)
                            },
                            onOpenModelPanel = { screen = "modelPanel" },
                            onBack = { screen = "launch" },
                        )
                        "game" -> {
                            val st = gameState
                            if (st != null) {
                                GameScreen(
                                    state = st, busy = busy, error = actionError,
                                    onAction = { type, extra -> doAction(type, extra) },
                                    onBackLobby = { screen = "lobby" },
                                    onOpenModelPanel = { screen = "modelPanel" },
                                    onTtsToggle = {
                                        ttsEnabled = !ttsEnabled
                                        if (!ttsEnabled) try { tts?.stop() } catch (_: Throwable) {}
                                    },
                                    ttsEnabled = ttsEnabled,
                                    autoState = autoState,
                                    onAutoControl = { cmd ->
                                        if (cmd == "speed") cycleSpeed() else onAutoControl(cmd)
                                    },
                                    onShareScript = { shareScript() },
                                )
                            }
                        }
                        "modelPanel" -> ModelPanelScreen(onClose = { screen = if (gameState != null) "game" else "launch" })
                        else -> LaunchScreen(
                            onLocalStart = { startLocal() },
                            onConnectPc = { url -> connectPc(url) },
                            onImportGguf = { importGgufLauncher.launch(arrayOf("*/*")) },
                            onOpenModelPanel = { screen = "modelPanel" },
                        )
                    }
                }
            }
        }
    }

    // ---------- 模式：本机离线 ----------
    private fun startLocal() {
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = com.rulebook.game.native.LocalModelRuntime.initBackend()
            runOnUiThread {
                if (ok) {
                    android.widget.Toast.makeText(this@MainActivity,
                        "本机 llama.cpp 原生引擎已就绪，开始离线怪谈", android.widget.Toast.LENGTH_SHORT).show()
                    screen = "lobby"
                } else {
                    android.widget.Toast.makeText(this@MainActivity,
                        "原生引擎初始化失败，将以纯离线人格继续（功能完整可玩）", android.widget.Toast.LENGTH_LONG).show()
                    screen = "lobby"
                }
            }
        }
    }

    private fun connectPc(url: String) {
        var u = url.trim()
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
        // 启动窗口打印的局域网地址形如 http://192.168.1.8:8787?token=xxxx：
        // 把 token 转成 apiKey（chatOpenAi 会带 Authorization: Bearer），baseUrl 去掉查询串。
        val token = try { android.net.Uri.parse(u).getQueryParameter("token") ?: "" } catch (_: Throwable) { "" }
        val base = u.substringBefore("?").trimEnd('/') + "/v1"
        val repo = AppRepository.get(this)
        repo.config.withSlots { m ->
            m.keys.toList().forEach { k ->
                m[k] = m[k]!!.copy(
                    provider = "openai", baseUrl = base,
                    model = k,          // 用槽位名让 PC 代理精确映射到同名的 6 个模型槽位
                    apiKey = token)
            }
        }
        repo.saveConfig()
        screen = "lobby"
    }

    // ---------- 游戏 ----------
    private fun startGame(scenarioId: String, rules: List<String>, replaceMode: Boolean,
                          corruption: String, nights: Int, difficulty: String, autoMode: Boolean = false, narrativeMode: Boolean = false, gameMode: String = "adventure") {
        if (replaceMode && rules.size < 3) {
            android.widget.Toast.makeText(this, "完全自定义规则时，请至少写 3 条规则（或选「保留场景基础守则」）",
                android.widget.Toast.LENGTH_LONG).show()
            return
        }
        busy = true
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val repo = AppRepository.get(this@MainActivity)
                val req = mapOf<String, Any?>(
                    "scenario_id" to scenarioId,
                    "custom_rules" to rules,
                    "custom_rules_mode" to if (replaceMode) "replace" else "append",
                    "corruption_mode" to corruption,
                    "nights_to_survive" to nights,
                    "difficulty" to difficulty,
                )
                // v2.3.10：开局兜底自动接入——本地有模型但槽位全离线时自动绑定（修复"导入了模型却没用上"）
                val autoBound = repo.autoBindIfUnbound()
                val built = repo.forgeScenario(System.currentTimeMillis()) // v2.0.4：执笔人随机剧本
                val g = repo.newGame(req + ("scenario_override" to built) + ("narrative_mode" to narrativeMode) + ("game_mode" to gameMode))
                pendingGameId = g.id
                gameState = g.toPublic()
                spokenLogCount = gameState?.logs?.size ?: 0
                runOnUiThread {
                    busy = false
                    screen = "game"
                    if (autoBound != null) {
                        android.widget.Toast.makeText(this@MainActivity,
                            "已自动接入本机模型：$autoBound", android.widget.Toast.LENGTH_LONG).show()
                    }
                    if (autoMode) startAutoPilot()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    busy = false
                    actionError = e.message
                }
            }
        }
    }

    /** v2.0.3：全自动观战模式——AutoPilot 接管玩家角色直到终局 */
    /** v2.3.10：观战速度三档循环（快/中/慢） */
    private val speeds = listOf(1200L to "快", 2600L to "中", 5000L to "慢")
    private var speedIdx = 1
    private fun cycleSpeed() {
        speedIdx = (speedIdx + 1) % speeds.size
        pilot?.speedMs = speeds[speedIdx].first
        android.widget.Toast.makeText(this,
            "观战速度：${speeds[speedIdx].second}（每步 ${speeds[speedIdx].first / 1000.0} 秒）",
            android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun startAutoPilot() {
        val gid = pendingGameId ?: return
        val repo = AppRepository.get(this)
        pilot?.stop()
        pilot = AutoPilot(repo, gid, speedMs = 1200L,
            onTick = { st ->
                runOnUiThread {
                    gameState = st; busy = false
                    // v2.0.9：终局战绩闭环（去重）——执笔人下一局按战绩调整杀心
                    if (st.result != null && !recordedGames.contains(gid)) {
                        recordedGames.add(gid)
                        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            try {
                                val g2 = AppRepository.get(this@MainActivity).game(gid)
                                g2?.let { repo.recordResult(st.result!!.win, st.result!!.title, it.exportScript(), st.result!!.scriptSource) }
                            } catch (_: Throwable) {}
                        }
                    }
                }
            },
            onError = { msg -> runOnUiThread { actionError = msg } })
        autoState = "running"
        pilot!!.narrative = AppRepository.get(this).game(gid)?.narrativeMode == true
        pilot!!.start(lifecycleScope)
    }

    /** v2.0.8：系统分享面板导出剧本战报 */
    private fun shareScript() {
        val g = pendingGameId?.let { AppRepository.get(this).game(it) } ?: return
        val text = try { g.exportScript() } catch (_: Throwable) { return }
        try {
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "诡夜守则剧本战报")
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(i, "分享剧本战报"))
        } catch (_: Throwable) {}
    }

    private fun onAutoControl(cmd: String) {
        when (cmd) {
            "pause" -> { pilot?.paused = true; autoState = "paused" }
            "resume" -> { pilot?.paused = false; autoState = "running" }
            "stop" -> { pilot?.stop(); autoState = null }
        }
    }

    private fun doAction(type: String, extra: Map<String, String>) {
        val gid = pendingGameId ?: return
        if (busy) return
        busy = true
        actionError = null
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val repo = AppRepository.get(this@MainActivity)
                val act = com.rulebook.game.engine.Action(
                    type = type,
                    room = extra["room"],
                    option = extra["option"],
                    item = extra["item"],
                    text = extra["text"],
                    target = extra["target"],
                )
                val st = repo.handleAction(gid, act)
                runOnUiThread {
                    gameState = st
                    busy = false
                    // v2.0.9：终局战绩闭环（手动模式同样记录）
                    if (st.result != null && !recordedGames.contains(gid)) {
                        recordedGames.add(gid)
                        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            try {
                                val g2 = AppRepository.get(this@MainActivity).game(gid)
                                g2?.let { AppRepository.get(this@MainActivity).recordResult(st.result!!.win, st.result!!.title, it.exportScript(), st.result!!.scriptSource) }
                            } catch (_: Throwable) {}
                        }
                    }
                    if (ttsEnabled) speakNewLogs(st)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    busy = false
                    actionError = if (e is GameException) e.message else "操作失败：${e.message}"
                }
            }
        }
    }

    private fun speakNewLogs(st: PublicState) {
        val newOnes = st.logs.takeLast(maxOf(0, st.logs.size - spokenLogCount))
        newOnes.filter { it.kind == "chat" || it.kind == "narration" }.takeLast(3).forEach { l ->
            try {
                tts?.speak((l.speaker?.plus("：") ?: "") + l.text, android.speech.tts.TextToSpeech.QUEUE_ADD,
                    null, l.id.toString())
            } catch (_: Throwable) {}
        }
        spokenLogCount = st.logs.size
    }

    private fun initTts() {
        try {
            tts = android.speech.tts.TextToSpeech(applicationContext) { status ->
                if (status == android.speech.tts.TextToSpeech.SUCCESS && tts != null) {
                    val r = tts!!.setLanguage(java.util.Locale.CHINA)
                    ttsReady = r != android.speech.tts.TextToSpeech.LANG_MISSING_DATA &&
                        r != android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED
                    tts!!.setPitch(com.rulebook.game.engine.Tunables.ttsPitch.toFloat())
                    tts!!.setSpeechRate(com.rulebook.game.engine.Tunables.ttsRate.toFloat())
                }
            }
        } catch (_: Throwable) {}
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when (screen) {
            "game" -> { pilot?.stop(); autoState = null; screen = "lobby" }
            "modelPanel" -> { screen = if (gameState != null) "game" else "launch" }
            "lobby" -> { screen = "launch" }
            else -> { pilot?.stop(); autoState = null; finish() }
        }
    }

    /** 系统内存压力回调：接到低内存信号就释放驻留模型（借鉴 PocketPal Auto Offload / MobiInfer 弹性缓存） */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            com.rulebook.game.native.LocalModelRuntime.onTrimMemory(level)
        }
    }

    override fun onDestroy() {
        pilot?.stop()
        try { tts?.stop(); tts?.shutdown() } catch (_: Throwable) {}
        com.rulebook.game.native.LocalModelRuntime.onTrimMemory(15)
        super.onDestroy()
    }
}

private typealias File = java.io.File
