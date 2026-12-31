package com.rulebook.game.ui

import com.rulebook.game.llm.SlotConfig
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.rulebook.game.data.AppRepository
import com.rulebook.game.data.PhoneCatalog
import com.rulebook.game.engine.Tunables

/** 本地模型部署 / 状态面板（v2.0.2：状态驱动重组 + 槽位级 provider/模型/地址 完整可编辑） */
@Composable
fun ModelPanelScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val repo = AppRepository.get(ctx)
    var overview by remember { mutableStateOf(repo.engineOverview()) }
    var probesText by remember { mutableStateOf("正在探测各角色引擎…") }
    var engineUrl by remember { mutableStateOf(repo.config.slots["survivor_1"]?.baseUrl?.ifEmpty { Tunables.DEFAULT_ENGINE_URL } ?: Tunables.DEFAULT_ENGINE_URL) }
    var engineKey by remember { mutableStateOf(repo.config.slots["survivor_1"]?.apiKey ?: "") }
    var tunablesTick by remember { mutableStateOf(0) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    // v2.0.2 核心：收集配置版本流——任何槽位修改都会触发本面板自动重组（状态驱动，非命令式刷新）
    val configVersion by repo.config.version.collectAsState()
    LaunchedEffect(configVersion) { overview = repo.engineOverview() }
    LaunchedEffect(Unit) {
        val probes = repo.probeAll()
        probesText = probes.entries.joinToString("\n") { (slot, r) ->
            "${SlotNames.name(slot)}[${slot}] → ${r.status}：${r.detail}"
        }
    }

    Column(Modifier.fillMaxSize().background(Color(0xFF0D0B0E)).verticalScroll(rememberScrollState())
        .padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("本地 AI 模型矩阵", color = Color(0xFFF0DADA), fontWeight = FontWeight.Bold, fontSize = 17.sp)
            Spacer(Modifier.weight(1f))
            OutlinedButton(onClick = onClose, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                Text("关闭 ✕", fontSize = 12.sp)
            }
        }
        Text("每个角色可绑定不同本地模型 · 失败自动降级离线人格", color = AppColors.muted, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))

        Text(overview, color = Color(0xFFCBBFD0), fontSize = 12.sp, lineHeight = 17.sp,
            modifier = Modifier.fillMaxWidth().background(AppColors.panel, RoundedCornerShape(6.dp)).padding(10.dp))
        Spacer(Modifier.height(4.dp))
        var benchText by remember { mutableStateOf("") }
        var benching by remember { mutableStateOf(false) }
        Button(onClick = {
            if (benching) return@Button
            benching = true
            benchText = "测速中（生成一段短文本）…"
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val gguf = repo.config.slots["survivor_1"]?.ggufFile ?: ""
                val t0 = System.currentTimeMillis()
                val out = com.rulebook.game.native.LocalModelRuntime.generateBlocking(
                    gguf, "你是测速工具。", "只回复四个字：引擎正常", 16)
                val ms = System.currentTimeMillis() - t0
                val speed = com.rulebook.game.native.LocalModelRuntime.getLastSpeedText()
                benchText = if (out != null) "测速完成（${ms}ms）：$speed" else "测速失败：模型未加载，请先下载并绑定"
                benching = false
            }
        }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8F2424)),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
            Text(if (benching) "测速中…" else "⚡ 本机推理测速（PocketPal 式 benchmark）", fontSize = 11.sp)
        }
        if (benchText.isNotEmpty()) Text(benchText, color = AppColors.green, fontSize = 11.sp)
        Spacer(Modifier.height(6.dp))
        Text(probesText, color = Color(0xFFCBBFD0), fontSize = 11.sp, lineHeight = 15.sp,
            modifier = Modifier.fillMaxWidth().background(AppColors.panel, RoundedCornerShape(6.dp)).padding(10.dp))
        Spacer(Modifier.height(12.dp))

        Text("方案 A · 手机本机 GGUF 模型下载", color = Color(0xFFF0D6B0), fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Spacer(Modifier.height(6.dp))
        PhoneCatalog.ITEMS.forEach { item ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                Text(item.title, color = Color(0xFFE6DFE6), fontSize = 12.sp, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = { repo.setupDownload("files", "android_local", listOf(item.ggufFile)) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                    Text("下载", fontSize = 11.sp)
                }
            }
        }
        Row {
            Button(onClick = { repo.setupDownload("tiny", "android_local", null) },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8F2424)),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) { Text("一键部署·超轻量", fontSize = 11.sp) }
            Spacer(Modifier.width(6.dp))
            Button(onClick = { repo.setupDownload("quick", "android_local", null) },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8F2424)),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) { Text("一键部署·双模型", fontSize = 11.sp) }
            Spacer(Modifier.width(6.dp))
            OutlinedButton(onClick = { repo.setupDownload("full", "android_local", null) },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) { Text("全部三档", fontSize = 11.sp) }
        }
        repo.activeTasks().take(2).forEach { t ->
            Spacer(Modifier.height(8.dp))
            Text("[任务 ${t.id.takeLast(8)}] ${t.state} ${t.progress}%",
                color = if (t.state == "error") AppColors.red else AppColors.green, fontSize = 12.sp)
            Text(t.snapshotLogs().takeLast(5).joinToString("\n"), color = Color(0xFFA8D5B2),
                fontSize = 10.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
        }

        Spacer(Modifier.height(14.dp))
        Text("方案 B · 接入本机推理引擎 API（MobiInfer / PocketPal，可吃 NPU/GPU 加速）",
            color = Color(0xFFF0D6B0), fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(value = engineUrl, onValueChange = { engineUrl = it },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            textStyle = LocalTextStyle.current.copy(color = Color.White, fontSize = 12.sp),
            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = AppColors.red))
        Spacer(Modifier.height(4.dp))
        OutlinedTextField(value = engineKey, onValueChange = { engineKey = it },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            placeholder = { Text("API Key（没设留空）", color = AppColors.muted, fontSize = 11.sp) },
            textStyle = LocalTextStyle.current.copy(color = Color.White, fontSize = 12.sp),
            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = AppColors.red))
        Spacer(Modifier.height(6.dp))
        Button(onClick = {
            scope.launch {
                val base = engineUrl.trim()
                repo.config.snapshot().map { it.first }.forEach { k ->
                    repo.config.updateSlot(k, repo.config.slots[k]!!.copy(
                        provider = "openai", baseUrl = base, apiKey = engineKey, model = "local-model"))
                }
                repo.saveConfig()
                probesText = "已切换为外部引擎模式：$base（可在下方槽位卡逐角色微调）"
            }
        }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8F2424))) {
            Text("连接并接管全部角色", fontSize = 12.sp)
        }

        Spacer(Modifier.height(14.dp))
        Row {
            OutlinedButton(onClick = { repo.config.offlineMode(true); repo.saveConfig() }) { Text("切为纯离线人格", fontSize = 12.sp) }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = { repo.config.offlineMode(false); repo.saveConfig() }) { Text("恢复本机模型", fontSize = 12.sp) }
        }

        Spacer(Modifier.height(14.dp))
        Text("角色与模型绑定（provider / 模型 / 地址逐槽位自由配置）",
            color = Color(0xFFF0D6B0), fontWeight = FontWeight.Bold, fontSize = 14.sp)
        val allGguf = repo.allGgufNames()
        repo.config.snapshot().forEach { (slot, sc) ->
            Spacer(Modifier.height(6.dp))
            SlotEditorCard(slot, sc, allGguf, repo)
        }

        Spacer(Modifier.height(14.dp))
        Text("全自动观战：由谁替玩家做关键决策（遭遇抉择/投票）", color = Color(0xFFF0D6B0), fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("survivor_1" to "林晚", "survivor_2" to "陈默", "survivor_3" to "老周",
                "host" to "主持人").forEach { (slot, label) ->
                FilterChip(selected = repo.config.autoDecisionSlot == slot,
                    onClick = { repo.config.autoDecisionSlot = slot; repo.saveConfig() },
                    label = { Text(label, fontSize = 11.sp) })
            }
        }
        Text("提示：选一个绑定较强模型的槽位，观战决策质量更高。",
            color = AppColors.muted, fontSize = 11.sp, modifier = Modifier.padding(bottom = 4.dp))
        Spacer(Modifier.height(14.dp))
        Text("推理参数调优（自动按设备适配，可手动覆盖）", color = Color(0xFFF0D6B0), fontWeight = FontWeight.Bold, fontSize = 14.sp)
        TunablesRow("线程数", Tunables.llamaThreads.toString()) { v -> Tunables.llamaThreads = v }
        TunablesRow("上下文窗口", Tunables.llamaCtxSize.toString()) { v -> Tunables.llamaCtxSize = v }
        TunablesRow("本机最大生成", Tunables.llamaMaxTokens.toString()) { v -> Tunables.llamaMaxTokens = v }
        TunablesRow("API 超时(ms)", Tunables.httpTimeoutMs.toString()) { v -> Tunables.httpTimeoutMs = v }
        Button(onClick = { repo.saveConfig(); tunablesTick++; overview = repo.engineOverview() },
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8F2424)),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
            Text("保存参数到配置", fontSize = 12.sp)
        }
        Spacer(Modifier.height(14.dp))
        Text("战报档案（battle_reports，执笔人下一局会读战绩情报）", color = Color(0xFFF0D6B0), fontWeight = FontWeight.Bold, fontSize = 14.sp)
        val reports = remember(configVersion) { repo.recentReports(5) }
        if (reports.isEmpty()) {
            Text("还没有战报留档——打完一局后这里会出现完整的执笔人剧本档案。", color = AppColors.muted, fontSize = 11.sp)
        }
        reports.forEach { (name, text) ->
            var show by remember(name) { mutableStateOf(false) }
            Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)
                .background(AppColors.panel, RoundedCornerShape(6.dp)).padding(10.dp)) {
                Row(Modifier.clickable { show = !show }) {
                    Text(if (show) "▾ " else "▸ ", color = AppColors.gold, fontSize = 12.sp)
                    Text("战报 $name（${text.length} 字）", color = Color(0xFFE6DFE6), fontSize = 12.sp)
                }
                if (show) {
                    Text(text, color = Color(0xFFCBBFD0), fontSize = 11.sp, lineHeight = 15.sp,
                        modifier = Modifier.padding(top = 6.dp))
                }
            }
        }
        Spacer(Modifier.height(30.dp))
    }
}

@Composable
private fun TunablesRow(label: String, value: String, onCommit: (Int) -> Unit) {
    var text by remember(label) { mutableStateOf(value) }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
        Text(label, color = Color(0xFFD5CBD6), fontSize = 12.sp, modifier = Modifier.width(120.dp))
        OutlinedTextField(
            value = text, onValueChange = { text = it.filter { c -> c.isDigit() } },
            modifier = Modifier.width(140.dp).height(52.dp), singleLine = true,
            textStyle = LocalTextStyle.current.copy(color = Color.White, fontSize = 12.sp),
            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = AppColors.red),
        )
        Spacer(Modifier.width(8.dp))
        TextButton(onClick = { text.toIntOrNull()?.let(onCommit) }) { Text("应用", fontSize = 11.sp) }
    }
}

/** 单槽位编辑卡：provider 三选 + 本机模型下拉 + 外部引擎地址/密钥 */
@Composable
private fun SlotEditorCard(slot: String, sc: com.rulebook.game.llm.SlotConfig, allGguf: List<String>, repo: AppRepository) {
    Column(Modifier.fillMaxWidth().background(AppColors.panel, RoundedCornerShape(6.dp)).padding(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${SlotNames.name(slot)} [${slot}]", color = Color(0xFFE6DFE6), fontWeight = FontWeight.Bold, fontSize = 13.sp)
            Spacer(Modifier.weight(1f))
            Text("${sc.provider} · ${sc.model.ifEmpty { sc.ggufFile.ifEmpty { "-" } }}",
                color = Color(0xFFB89FD1), fontSize = 10.sp)
        }
        Spacer(Modifier.height(6.dp))
        Row {
            listOf("android_local" to "本机模型", "openai" to "外部API", "mock" to "离线人格").forEach { (p, label) ->
                FilterChip(
                    selected = sc.provider == p,
                    onClick = {
                        repo.config.updateSlot(slot, sc.copy(
                            provider = p,
                            model = when {
                                p == "mock" -> "离线人格"
                                p == "openai" -> sc.model.ifEmpty { "local-model" }
                                else -> sc.ggufFile.removeSuffix(".gguf").ifEmpty { sc.model }
                            }))
                        repo.saveConfig()
                    },
                    label = { Text(label, fontSize = 11.sp) },
                )
                Spacer(Modifier.width(4.dp))
            }
        }
        when (sc.provider) {
            "android_local" -> {
                if (allGguf.isEmpty()) {
                    Text("（本地还没有 GGUF 模型：先在上方下载或从手机存储导入）",
                        color = AppColors.muted, fontSize = 11.sp, modifier = Modifier.padding(vertical = 4.dp))
                }
                allGguf.forEach { g ->
                    Text(
                        (if (g == sc.ggufFile) "● " else "○ ") + g,
                        color = if (g == sc.ggufFile) AppColors.green else Color(0xFFCBBFD0),
                        fontSize = 11.sp,
                        modifier = Modifier.fillMaxWidth().clickable {
                            repo.config.updateSlot(slot, sc.copy(
                                provider = "android_local", ggufFile = g, model = g.removeSuffix(".gguf")))
                            repo.saveConfig()
                        }.padding(vertical = 3.dp),
                    )
                }
            }
            "openai" -> {
                var baseUrl by remember(slot) { mutableStateOf(sc.baseUrl.ifEmpty { Tunables.DEFAULT_ENGINE_URL }) }
                var apiKey by remember(slot) { mutableStateOf(sc.apiKey) }
                OutlinedTextField(value = baseUrl, onValueChange = { baseUrl = it },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    textStyle = LocalTextStyle.current.copy(color = Color.White, fontSize = 11.sp),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = AppColors.red))
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(value = apiKey, onValueChange = { apiKey = it },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    placeholder = { Text("API Key（可留空）", color = AppColors.muted, fontSize = 10.sp) },
                    textStyle = LocalTextStyle.current.copy(color = Color.White, fontSize = 11.sp),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = AppColors.red))
                Spacer(Modifier.height(4.dp))
                Button(onClick = {
                    repo.config.updateSlot(slot, sc.copy(baseUrl = baseUrl.trim(), apiKey = apiKey.trim()))
                    repo.saveConfig()
                }, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                    Text("保存该角色地址", fontSize = 11.sp)
                }
            }
            else -> Text("离线人格：无需模型，角色由内置大脑驱动", color = AppColors.muted, fontSize = 11.sp)
        }
    }
}

/** 槽位名集中定义（消灭 UI 里散落的两份重复 map） */
object SlotNames {
    val MAP = mapOf(
        "host" to "主持人",
        "survivor_1" to "林晚", "survivor_2" to "陈默", "survivor_3" to "老周",
        "survivor_4" to "苏叶", "survivor_5" to "阿凯",
        "scriptwriter" to "执笔人（它）",
    )
    fun name(slot: String): String = MAP[slot] ?: slot
}
