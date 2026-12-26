package com.rulebook.game.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.rulebook.game.data.AppRepository
import com.rulebook.game.data.PhoneCatalog

/** 本地模型部署 / 状态面板（对齐网页版 modelDrawer 全部功能） */
@Composable
fun ModelPanelScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val repo = AppRepository.get(ctx)
    var overview by remember { mutableStateOf(repo.engineOverview()) }
    var probesText by remember { mutableStateOf("正在探测各角色引擎…") }
    var tick by remember { mutableStateOf(0L) }
    var engineUrl by remember { mutableStateOf(repo.config.slots["survivor_1"]?.baseUrl?.ifEmpty { "http://127.0.0.1:8080/v1" } ?: "http://127.0.0.1:8080/v1") }
    var engineKey by remember { mutableStateOf("") }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    LaunchedEffect(Unit) {
        overview = repo.engineOverview() // v2.0.1：进入面板即刷新（导入/下载后立即可见）
        val probes = repo.probeAll()
        probesText = probes.entries.joinToString("\n") { (slot, r) ->
            val name = mapOf("host" to "主持人", "survivor_1" to "林晚", "survivor_2" to "陈默",
                "survivor_3" to "老周", "survivor_4" to "苏叶", "survivor_5" to "阿凯")[slot] ?: slot
            "$name[${slot}] → ${r.status}：${r.detail}"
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

        // 引擎概览
        Text(overview, color = Color(0xFFCBBFD0), fontSize = 12.sp, lineHeight = 17.sp,
            modifier = Modifier.fillMaxWidth().background(AppColors.panel, RoundedCornerShape(6.dp)).padding(10.dp))
        Spacer(Modifier.height(6.dp))
        Text(probesText, color = Color(0xFFCBBFD0), fontSize = 11.sp, lineHeight = 15.sp,
            modifier = Modifier.fillMaxWidth().background(AppColors.panel, RoundedCornerShape(6.dp)).padding(10.dp))
        Spacer(Modifier.height(12.dp))

        // 手机本机模型下载
        Text("方案 A · 手机本机 GGUF 模型下载", color = Color(0xFFF0D6B0), fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Text("模型直接保存在本应用内部存储，无需电脑、无需联网。下载后自动绑定到各角色。",
            color = AppColors.muted, fontSize = 12.sp)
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
        Spacer(Modifier.height(6.dp))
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

        // 下载任务进度
        repo.activeTasks().take(2).forEach { t ->
            Spacer(Modifier.height(8.dp))
            Text("[任务 ${t.id.takeLast(8)}] ${t.state} ${t.progress}%",
                color = if (t.state == "error") AppColors.red else AppColors.green, fontSize = 12.sp)
            Text(t.snapshotLogs().takeLast(5).joinToString("\n"), color = Color(0xFFA8D5B2),
                fontSize = 10.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
        }

        Spacer(Modifier.height(14.dp))
        // 方案 B：外部引擎
        Text("方案 B · 接入本机推理引擎 API（MobiInfer / PocketPal，可吃 NPU/GPU 加速）",
            color = Color(0xFFF0D6B0), fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Text("先在对应 App 里加载模型并开启「本地 API 服务」（默认端口 8080），再在此绑定。",
            color = AppColors.muted, fontSize = 12.sp)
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
                repo.config.slots.keys.forEach { k ->
                    repo.config.slots[k] = repo.config.slots[k]!!.copy(
                        provider = "openai", baseUrl = base, apiKey = engineKey, model = "local-model")
                }
                repo.saveConfig()
                probesText = "已切换为外部引擎模式：$base（可在下方槽位表微调）"
            }
        }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8F2424))) {
            Text("连接并接管全部角色", fontSize = 12.sp)
        }

        Spacer(Modifier.height(14.dp))
        // 离线/恢复
        Text("离线兜底 / 恢复本机模型", color = Color(0xFFF0D6B0), fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Row {
            OutlinedButton(onClick = { repo.config.offlineMode(true); repo.saveConfig()
                overview = repo.engineOverview() }) { Text("切为纯离线人格", fontSize = 12.sp) }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = { repo.config.offlineMode(false); repo.saveConfig()
                overview = repo.engineOverview() }) { Text("恢复本机模型", fontSize = 12.sp) }
        }

        Spacer(Modifier.height(14.dp))
        // 槽位绑定表
        Text("角色与模型绑定", color = Color(0xFFF0D6B0), fontWeight = FontWeight.Bold, fontSize = 14.sp)
        val slotNames = mapOf("host" to "主持人", "survivor_1" to "林晚", "survivor_2" to "陈默",
            "survivor_3" to "老周", "survivor_4" to "苏叶", "survivor_5" to "阿凯")
        val allGguf = repo.allGgufNames()
        repo.config.slots.forEach { (slot, sc) ->
            var expanded by remember(slot) { mutableStateOf(true) } // v2.0.1：默认展开，导入的模型直接可见可选
            Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)
                .background(AppColors.panel, RoundedCornerShape(6.dp)).padding(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${slotNames[slot] ?: slot} [${slot}]", color = Color(0xFFE6DFE6), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    Spacer(Modifier.weight(1f))
                    Text("${sc.provider} · ${sc.model.ifEmpty { sc.ggufFile.ifEmpty { "-" } }}",
                        color = Color(0xFFB89FD1), fontSize = 10.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { expanded = !expanded }) {
                    Text(if (expanded) "▾ 选择模型" else "▸ 选择模型", color = AppColors.gold, fontSize = 11.sp)
                }
                if (expanded) {
                    allGguf.forEach { g ->
                        Text(
                            (if (g == sc.ggufFile) "● " else "○ ") + g,
                            color = if (g == sc.ggufFile) AppColors.green else Color(0xFFCBBFD0),
                            fontSize = 11.sp,
                            modifier = Modifier.fillMaxWidth().clickable {
                                repo.config.slots[slot] = sc.copy(
                                    provider = "android_local", ggufFile = g, model = g.removeSuffix(".gguf"))
                                repo.saveConfig()
                                overview = repo.engineOverview()
                            }.padding(vertical = 2.dp),
                        )
                    }
                    Text("○ 离线人格（mock）", color = AppColors.muted, fontSize = 11.sp,
                        modifier = Modifier.fillMaxWidth().clickable {
                            repo.config.slots[slot] = sc.copy(provider = "mock", model = "离线人格")
                            repo.saveConfig()
                        }.padding(vertical = 2.dp))
                }
            }
        }
        Spacer(Modifier.height(30.dp))
    }
}
