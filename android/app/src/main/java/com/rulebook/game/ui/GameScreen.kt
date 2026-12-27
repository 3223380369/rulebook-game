package com.rulebook.game.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rulebook.game.data.AppRepository
import com.rulebook.game.engine.LogEntry
import com.rulebook.game.engine.PublicState
import com.rulebook.game.engine.RuleStatus

/** 游戏主界面（对齐网页版 gameView：地图/物品/行动、遭遇、投票、信息流、发言、AI 卡、规则墙、结局） */
@Composable
fun GameScreen(
    state: PublicState,
    busy: Boolean,
    error: String?,
    onAction: (type: String, extra: Map<String, String>) -> Unit,
    onBackLobby: () -> Unit,
    onOpenModelPanel: () -> Unit,
    onTtsToggle: () -> Unit,
    ttsEnabled: Boolean,
    autoState: String? = null,
    onAutoControl: (String) -> Unit = {},
    onShareScript: () -> Unit = {},
) {
    var filter by remember { mutableStateOf("all") }
    var speakText by remember { mutableStateOf("") }
    val manualEnabled = autoState == null // 全自动观战时禁用手动行动，避免与决策器抢锁
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()

    Column(Modifier.fillMaxSize().background(AppColors.bg)) {
        // 顶部栏
        Row(
            modifier = Modifier.fillMaxWidth().background(Color(0xFF0F0C12))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("诡夜守则", color = AppColors.red, fontWeight = FontWeight.Bold, fontSize = 17.sp, letterSpacing = 2.sp)
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onBackLobby, contentPadding = PaddingValues(4.dp)) {
                Text("返回大厅", fontSize = 12.sp, color = AppColors.muted)
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onTtsToggle, contentPadding = PaddingValues(4.dp)) {
                Text(if (ttsEnabled) "🔊朗读：开" else "🔊朗读：关", fontSize = 12.sp,
                    color = if (ttsEnabled) AppColors.gold else AppColors.muted)
            }
            OutlinedButton(onClick = onOpenModelPanel, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                Text("模型部署", fontSize = 12.sp)
            }
        }

        // v2.0.11：信息流过滤前移（供自动滚动使用）
        val shownAll = state.logs.filter { l ->
            when (filter) {
                "story" -> l.kind == "story" || l.kind == "event" || l.kind == "rule" || l.kind == "narration"
                "chat" -> l.kind == "chat" && l.speaker != null
                "vote" -> l.kind == "vote" || l.kind == "narration"
                else -> true
            }
        }
        val shownSize = shownAll.size
        LaunchedEffect(shownSize, autoState) {
            if (autoState != null && shownSize > 0) {
                // v2.2.6 修复"一直跳动乱晃"：仅当用户本就停在底部附近时才跟随新消息，
                // 且用瞬时 scrollToItem——不再每条消息强行 animate 拽回底部（用户上滑即获得自由）
                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                if (lastVisible >= shownSize - 3) listState.scrollToItem(shownSize - 1)
            }
        }
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
            // AutoPilot 控制条
            if (autoState != null) {
                item {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().background(Color(0xFF241B26), RoundedCornerShape(6.dp)).padding(10.dp)) {
                        Text(if (autoState == "running") "🤖 AI 全自动进行中…（AI 自己移动/抉择/投票）" else "⏸ 自动模式已暂停",
                            color = AppColors.gold, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { onAutoControl(if (autoState == "running") "pause" else "resume") },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                            Text(if (autoState == "running") "暂停" else "继续", fontSize = 12.sp)
                        }
                        TextButton(onClick = { onAutoControl("speed") },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                            Text("速度", fontSize = 12.sp)
                        }
                        TextButton(onClick = { onAutoControl("stop") },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                            Text("接管手动", fontSize = 12.sp)
                        }
                    }
                }
            }
            // banner
            item {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(state.title, color = Color(0xFFF4E4E4), fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Spacer(Modifier.width(8.dp))
                    Text("第 ${state.turn} / ${state.maxTurns} 夜", color = Color(0xFFE4C8C8), fontSize = 12.sp,
                        modifier = Modifier.background(Color(0xFF251C28), RoundedCornerShape(12.dp)).padding(horizontal = 8.dp, vertical = 2.dp))
                    if (state.godView) {
                        Text("👁 上帝视角", color = Color(0xFFB89FD1), fontSize = 11.sp,
                            modifier = Modifier.background(Color(0xFF2A2136), RoundedCornerShape(12.dp))
                                .padding(horizontal = 8.dp, vertical = 2.dp))
                    }
                    Text(when (state.phase) {
                        "explore" -> "解谜探索"
                        "judge" -> "规则审判 · 投票"
                        else -> "已终局"
                    }, color = AppColors.gold, fontSize = 12.sp,
                        modifier = Modifier.padding(start = 6.dp).background(Color(0xFF251C28), RoundedCornerShape(12.dp)).padding(horizontal = 8.dp, vertical = 2.dp))
                }
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("理智 SAN ${state.san}/${state.maxSan}", color = AppColors.muted, fontSize = 12.sp)
                    Spacer(Modifier.width(8.dp))
                    Box(Modifier.weight(1f).height(8.dp).background(Color(0xFF241B26), RoundedCornerShape(4.dp))) {
                        Box(Modifier.fillMaxWidth(state.san.toFloat() / state.maxSan).fillMaxHeight()
                            .background(Color(0xFFD64545), RoundedCornerShape(4.dp)))
                    }
                    Spacer(Modifier.width(8.dp))
                    Text("线索 ${state.clues} · 异常存活 ${state.nAnomalyAlive}/${state.nAnomalyTotal}", color = AppColors.muted, fontSize = 11.sp)
                }
                // v2.0.11：固定高度，防 busyLabel 切换导致整体布局跳动
                Box(Modifier.fillMaxWidth().height(20.dp)) {
                    if (state.busyLabel.isNotEmpty()) {
                        Text("⏳ ${state.busyLabel}", color = AppColors.gold, fontSize = 12.sp, maxLines = 1)
                    }
                }
                error?.let {
                    Text(it, color = AppColors.red, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                }
                Spacer(Modifier.height(10.dp))
            }

            // v2.3：当面对抗面板
            state.duel?.let { d ->
                item {
                    Column(Modifier.fillMaxWidth().background(Color(0xFF2A2136), RoundedCornerShape(8.dp))
                        .border(1.dp, Color(0xFFB89FD1), RoundedCornerShape(8.dp)).padding(14.dp)) {
                        Text("当 面 对 抗 · " + (if (d.kind == "rps") "剪刀石头布" else if (d.kind == "dice") "摇骰比大小" else "翻牌比大小"),
                            color = Color(0xFFD9B8FF), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("对手：" + d.opponentName, color = AppColors.muted, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        if (d.kind == "rps") {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("rock" to "石头", "paper" to "布", "scissors" to "剪刀").forEach { (p, label) ->
                                    Button(onClick = { onAction("duel_pick", mapOf("option" to d.kind, "text" to p)) },
                                        enabled = !busy && state.can["duel_pick"] == true,
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8F2424)),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) { Text(label, fontSize = 12.sp) }
                                }
                            }
                        } else {
                            Button(onClick = { onAction("duel_pick", mapOf("option" to d.kind, "text" to (1..6).random().toString())) },
                                enabled = !busy && state.can["duel_pick"] == true,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8F2424))) {
                                Text(if (d.kind == "dice") "🎲 摇骰！" else "🃏 翻牌！", fontSize = 13.sp)
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }
            }

            // 遭遇卡
            state.pendingEvent?.let { ev ->
                item {
                    Column(Modifier.fillMaxWidth()
                        .background(Color(0xFF2E1620), RoundedCornerShape(8.dp))
                        .border(1.dp, Color(0xFFA83434), RoundedCornerShape(8.dp))
                        .padding(14.dp)) {
                        Text("异 常 遭 遇 · 抉 择", color = Color(0xFFFF8A8A), fontSize = 11.sp, letterSpacing = 3.sp)
                        Text(ev.title, color = Color(0xFFFFE4E4), fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.padding(vertical = 4.dp))
                        Text(ev.desc, color = Color(0xFFE3D3D6), fontSize = 13.sp, lineHeight = 19.sp)
                        Spacer(Modifier.height(8.dp))
                        ev.options.forEach { o ->
                            Button(
                                onClick = { onAction("choose", mapOf("option" to o.id)) },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).height(44.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF140E14)),
                                shape = RoundedCornerShape(5.dp),
                            ) { Text(o.label, fontSize = 12.sp) }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }
            }

            // 投票面板
            if (state.phase == "judge" && state.can["vote"] == true) {
                item {
                    Column(Modifier.fillMaxWidth().background(Color(0xFF241622), RoundedCornerShape(8.dp))
                        .border(1.dp, Color(0xFF8C3B6C), RoundedCornerShape(8.dp)).padding(12.dp)) {
                        Text("夜间审判投票：你认为谁是「它」？", color = Color(0xFFF2C4E0), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            state.aiPlayers.filter { it.alive }.forEach { p ->
                                Button(
                                    onClick = { onAction("vote", mapOf("target" to p.id)) },
                                    enabled = !busy,
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8F2424)),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                ) { Text("投 ${p.name}", fontSize = 12.sp) }
                            }
                            OutlinedButton(
                                onClick = { onAction("vote", mapOf("target" to "skip")) },
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) { Text("跳过", fontSize = 12.sp) }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }
            }

            // 左列：地图 + 物品 + 行动（移动端单列流式）
            item {
                Text("场景地图 · 当前：${state.currentRoomName}", color = AppColors.gold, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Spacer(Modifier.height(4.dp))
                state.rooms.forEach { r ->
                    val here = r.id == state.currentRoom
                    Box(Modifier.fillMaxWidth().padding(vertical = 2.dp)
                        .background(if (here) Color(0xFF301B24) else Color(0xFF17131A), RoundedCornerShape(5.dp))
                        .border(1.dp, if (here) AppColors.red else AppColors.border, RoundedCornerShape(5.dp))
                        .clickable(enabled = state.can["move"] == true && !busy && manualEnabled) {
                            onAction("move", mapOf("room" to r.id))
                        }.padding(10.dp)) {
                        Column {
                            Text((if (here) "▸ " else "") + r.name + if (r.searchedThisTurn) "（已搜查）" else "" + if (r.exploreFull) "（探索已满）" else "",
                                color = if (here) Color.White else Color(0xFFE6DFE6), fontSize = 13.sp)
                            Text(r.desc, color = AppColors.muted, fontSize = 11.sp)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text("随身物品（点击使用）", color = AppColors.gold, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                if (state.inventory.isEmpty()) {
                    Text("背包空空如也，去搜查一下试试？", color = AppColors.muted, fontSize = 11.sp)
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        state.inventory.forEach { item ->
                            OutlinedButton(onClick = { onAction("use_item", mapOf("item" to item)) },
                                enabled = !busy && state.can["use_item"] == true,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                                Text(item, fontSize = 11.sp)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (state.phase == "explore") {
                    Button(onClick = { onAction("explore", emptyMap()) }, enabled = state.can["explore"] == true && !busy,
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8F2424))) {
                        Text("探索当前房间（触发遭遇）", fontSize = 13.sp)
                    }
                    Spacer(Modifier.height(4.dp))
                    OutlinedButton(onClick = { onAction("search", emptyMap()) }, enabled = state.can["search"] == true && !busy,
                        modifier = Modifier.fillMaxWidth().height(44.dp)) {
                        Text("仔细搜查（找线索/道具）", fontSize = 13.sp)
                    }
                    Spacer(Modifier.height(4.dp))
                    OutlinedButton(onClick = { onAction("end_explore", emptyMap()) }, enabled = state.can["end_explore"] == true && !busy,
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = AppColors.gold)) {
                        Text("结束探索 · 进入夜间审判", fontSize = 13.sp)
                    }
                    Spacer(Modifier.height(10.dp))
                }
            }

            // 信息流
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("all" to "全部记录", "story" to "遭遇探索", "chat" to "AI 群像", "vote" to "审判投票").forEach { (k, label) ->
                        FilterChip(selected = filter == k, onClick = { filter = k }, label = { Text(label, fontSize = 12.sp) })
                    }
                }
            }
            val shown = shownAll
            items(shown, key = { it.id }) { l -> LogRow(l) } // v2.0.11：稳定 key 消灭复用错位乱跳

            // 发言
            item {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 6.dp)) {
                    OutlinedTextField(
                        value = speakText, onValueChange = { speakText = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("对大家说点什么（提醒规则、质疑、拉票或自证清白）…", color = AppColors.muted, fontSize = 11.sp) },
                        textStyle = LocalTextStyle.current.copy(color = Color(0xFFE6DFE6), fontSize = 13.sp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = AppColors.red, unfocusedBorderColor = AppColors.border),
                        maxLines = 2,
                    )
                    Spacer(Modifier.width(6.dp))
                    Button(onClick = {
                        if (speakText.isNotBlank()) {
                            onAction("speak", mapOf("text" to speakText.trim()))
                            speakText = ""
                        }
                    }, enabled = !busy && state.can["speak"] == true,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8F2424)),
                        modifier = Modifier.height(52.dp)) { Text("发言", fontSize = 12.sp) }
                }
            }

            // 右列：规则墙 + AI 卡
            item {
                Spacer(Modifier.height(8.dp))
                Text("墙上守则（真/假需靠行动验证）", color = AppColors.gold, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Spacer(Modifier.height(4.dp))
                state.rules.forEach { r ->
                    // v2.0.11：上帝视角下规则真假全知
                    val effective = if (state.godView) (if (r.isTrue) RuleStatus.TRUE else RuleStatus.FALSE) else r.publicStatus
                    val bgc = when (effective) {
                        RuleStatus.TRUE -> Color(0xFF132018)
                        RuleStatus.FALSE -> Color(0xFF241216)
                        else -> Color(0xFF17131A)
                    }
                    val bc = when (effective) {
                        RuleStatus.TRUE -> Color(0xFF4DA35E)
                        RuleStatus.FALSE -> AppColors.red
                        else -> Color(0xFF584C5E)
                    }
                    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)
                        .background(bgc, RoundedCornerShape(4.dp)).border(1.dp, bc, RoundedCornerShape(4.dp)).padding(8.dp)) {
                        Text("${r.num}. ${r.text}" + when (effective) {
                            RuleStatus.TRUE -> "  [真]"
                            RuleStatus.FALSE -> "  [假]"
                            else -> if (r.hintTrue != null) "  （提示：更像${if (r.hintTrue == true) "真" else "假"}）" else ""
                        }, color = if (effective == RuleStatus.FALSE) Color(0xFFD99A9A) else Color(0xFFE6DCE8),
                            fontSize = 12.sp, lineHeight = 17.sp)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text("同困者（AI 模型驱动）", color = AppColors.gold, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                state.aiPlayers.forEach { p ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)
                        .background(Color(0xFF17131B), RoundedCornerShape(5.dp))
                        .border(1.dp, if (p.alive) Color(0xFF2F2737) else Color(0xFF3A2626), RoundedCornerShape(5.dp))
                        .padding(8.dp)) {
                        Row {
                            Text(p.name, color = if (p.alive) Color(0xFFEFE3EE) else AppColors.muted, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Spacer(Modifier.weight(1f))
                            // v2.0.11：上帝视角直接标记「它」
                            val godAnomaly = state.godView && state.anomalyIds.contains(p.id)
                            Text(when {
                                godAnomaly -> "〔它〕伪装中"
                                p.revealedRole == "anomaly" -> "异常·已净化"
                                p.revealedRole == "human" -> "无辜·被放逐"
                                !p.alive -> "出局"
                                else -> p.status
                            }, color = if (godAnomaly) Color(0xFFE04848) else if (p.alive) Color(0xFF9ED9A9) else Color(0xFFFF9B9B),
                                fontSize = 11.sp)
                        }
                        Text(p.personaShort, color = AppColors.muted, fontSize = 11.sp)
                        Text("模型：${p.model} · ${p.provider} · ${p.health}", color = Color(0xFFB89FD1), fontSize = 10.sp)
                        // v2.0.7：贝叶斯嫌疑条——众人对 TA 的怀疑程度（超过 2.0 显红）
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 3.dp)) {
                            Text("嫌疑 ", color = AppColors.muted, fontSize = 10.sp)
                            Box(Modifier.width(90.dp).height(6.dp).background(Color(0xFF241B26), RoundedCornerShape(3.dp))) {
                                Box(Modifier.fillMaxWidth((p.suspicionAvg / 5.0).toFloat().coerceIn(0f, 1f)).fillMaxHeight()
                                    .background(if (p.suspicionAvg >= 2.0) Color(0xFFE04848) else Color(0xFFB89FD1), RoundedCornerShape(3.dp)))
                            }
                            Text(" ${p.suspicionAvg}", color = AppColors.muted, fontSize = 10.sp)
                        }
                    }
                }
                Spacer(Modifier.height(60.dp))
            }
        }
    }

    // 结局弹窗
    state.result?.let { res ->
        androidx.compose.ui.window.Dialog(onDismissRequest = {}) {
            Column(Modifier.fillMaxWidth().background(AppColors.panel, RoundedCornerShape(10.dp))
                .border(1.dp, AppColors.red, RoundedCornerShape(10.dp)).padding(18.dp)) {
                Text((if (res.win) "【胜 】" else "【负 ·】") + res.title,
                    color = if (res.win) AppColors.green else AppColors.red, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                Spacer(Modifier.height(8.dp))
                Text(res.text, color = Color(0xFFE6DFE6), fontSize = 13.sp, lineHeight = 19.sp)
                Spacer(Modifier.height(10.dp))
                Text("本局规则真相揭晓", color = AppColors.gold, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                res.truths.forEach { t ->
                    Text("${t.first}. ${t.second}（${if (t.third) "真" else "假"}）",
                        color = if (t.third) Color(0xFF8BD39A) else Color(0xFFE97C7C), fontSize = 11.sp)
                }
                Spacer(Modifier.height(8.dp))
                Text("全部异常：「它」是：${res.anomalies.joinToString("、")}", color = Color(0xFFF0C878), fontSize = 12.sp)
                Spacer(Modifier.height(12.dp))
                Button(onClick = onShareScript, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3D311C))) {
                    Text("📤 分享本局剧本战报（执笔人生成+真相+漏洞）")
                }
                Spacer(Modifier.height(6.dp))
                Button(onClick = onBackLobby, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8F2424))) {
                    Text("再开一局（回到规则编辑）")
                }
            }
        }
    }
}

@Composable
private fun LogRow(l: LogEntry) {
    val bg = when (l.kind) {
        "chat" -> Color(0xFF18131C)
        "vote" -> Color(0xFF211526)
        "event" -> Color(0xFF1E1418)
        "story" -> Color(0xFF161219)
        "narration" -> Color(0xFF18140F)
        "rule" -> Color(0xFF221218)
        else -> Color(0xFF18131C)
    }
    val border = when (l.kind) {
        "chat" -> Color(0xFF8B6C9E)
        "vote" -> Color(0xFFA14F91)
        "event" -> AppColors.red
        "story" -> Color(0xFF6D5A48)
        "narration" -> AppColors.gold
        "rule" -> AppColors.red
        else -> Color(0xFF493D52)
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)
        .background(bg, RoundedCornerShape(5.dp))
        .border(1.dp, border.copy(alpha = 0.35f), RoundedCornerShape(5.dp))
        .padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 6.dp)
        .let { if (l.kind == "rule" || l.kind == "narration" || l.kind == "event") it.padding(start = 8.dp) else it }) {
        Row {
            Text(l.speaker ?: when (l.kind) {
                "rule" -> "【墙上守则】"
                "event" -> "异象结算"
                else -> ""
            }, color = Color(0xFFB7A9C4), fontWeight = FontWeight.Bold, fontSize = 11.sp)
            Spacer(Modifier.weight(1f))
            Text(l.modelTag ?: "", color = Color(0xFFB7A9C4).copy(alpha = 0.7f), fontSize = 10.sp)
            Text(" ${l.time}", color = AppColors.muted, fontSize = 10.sp)
        }
        Text(l.text, color = if (l.kind == "narration") Color(0xFFECD9AD) else Color(0xFFE6DCE8),
            fontSize = 13.sp, lineHeight = 18.sp,
            modifier = Modifier.padding(top = 2.dp))
    }
}
