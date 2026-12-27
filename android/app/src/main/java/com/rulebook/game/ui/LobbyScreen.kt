package com.rulebook.game.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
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
import com.rulebook.game.engine.Scenarios

/** 大厅：场景选择 + 规则编辑 + 参数 + 开局（对齐网页版 lobbyView） */
@Composable
fun LobbyScreen(
    onStart: (scenarioId: String, rules: List<String>, replaceMode: Boolean, corruption: String, nights: Int, difficulty: String, autoMode: Boolean, narrativeMode: Boolean, gameMode: String) -> Unit,
    onOpenModelPanel: () -> Unit,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val repo = AppRepository.get(ctx)
    var selected by remember { mutableStateOf(Scenarios.ALL[0].id) }
    var rulesText by remember { mutableStateOf("") }
    var replaceMode by remember { mutableStateOf(false) }
    var corruption by remember { mutableStateOf("mixed") }
    var nights by remember { mutableStateOf(4) }
    var difficulty by remember { mutableStateOf("normal") }
    var modelStatus by remember { mutableStateOf("模型状态检测中…") }
    var inspiring by remember { mutableStateOf(false) }
    var autoMode by remember { mutableStateOf(false) }
    var narrativeMode by remember { mutableStateOf(false) }
    var gameMode by remember { mutableStateOf("adventure") }
    var gameMode by remember { mutableStateOf("adventure") }

    var statsText by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        modelStatus = if (repo.config.allMock())
            "当前模式：纯离线人格（未加载本地大模型，游戏完整可玩）"
        else "本地模型连接：${repo.config.slots.count { it.value.provider != "mock" }}/7 个槽位已配置"
        statsText = repo.statsContext() // v2.0.10：执笔人战绩档案上大厅
    }

    val inspireLines = listOf(
        "午夜十二点后，如果听到走廊里有小皮鞋的声音，请立刻关掉手电筒蹲下",
        "本区域绝对安全，你可以相信任何主动握你手的人",
        "墙上的守则如果突然多出一条红字，请假装没有看见",
        "千万不要在玻璃反光里数清楚一共有几个人",
        "如果有人借你的打火机，把打火机给他，但不要碰他的手指",
        "凌晨三点整，广播念到谁的名字，谁就必须立刻大声回答「我在」",
        "同一个人如果十分钟内向你问了两次路，不要告诉他出口的方向",
        "发现同伴的影子突然少了一半时，请立刻远离他至少三步",
        "穿黄色清洁服的人说的所有话都要反着听",
        "任何时候都不要独自走进没有贴门牌号的房间",
        "当你闻到大蒜味时说明周围安全，闻到香烛味请立刻闭气",
        "手机没有信号却能收到自己的短信时，千万不要点开",
    )

    Column(
        modifier = Modifier.fillMaxSize().background(AppColors.bg).verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← 返回", color = AppColors.muted) }
            Spacer(Modifier.weight(1f))
            OutlinedButton(onClick = onOpenModelPanel, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
                Text("本地模型部署 / 状态", fontSize = 12.sp)
            }
        }
        Spacer(Modifier.height(8.dp))
        // hero
        Text("第 7 号异常档案 · 玩家自定规则协议", color = AppColors.red, fontSize = 12.sp, letterSpacing = 3.sp)
        Spacer(Modifier.height(6.dp))
        Text("规则由你写下，而「它」混迹其中。", color = Color(0xFFF3E9E9), fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text("主线只有一个：活下去。每局剧本与规则由「执笔人」（一个专门的模型）随机书写——它想用规则写死所有人，但被迫在规则里留下一道门缝。找到漏洞，你就能逃出去。AI 幸存者由你本地部署的不同大模型扮演，与你一同被困：探索验证真假规则、听他们互相指认、在夜间审判投出那一票。", color = Color(0xFFBFB4C2), fontSize = 13.sp, lineHeight = 19.sp)
        Spacer(Modifier.height(14.dp))

        Text("1. 选择副本场景", color = Color(0xFFE8D9D9), fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Scenarios.ALL.forEach { sc ->
            val active = sc.id == selected
            Column(
                modifier = Modifier.fillMaxWidth()
                    .background(if (active) Color(0xFF28161D) else Color(0xFF19141C))
                    .border(1.dp, if (active) AppColors.red else AppColors.border, RoundedCornerShape(6.dp))
                    .clickable { selected = sc.id }
                    .padding(12.dp)
            ) {
                Text(sc.name, color = Color(0xFFF2DCDC), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text(sc.tagline, color = AppColors.muted, fontSize = 12.sp)
            }
            Spacer(Modifier.height(8.dp))
        }

        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("2. 填写你的怪谈规则 ", color = Color(0xFFE8D9D9), fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text("（一行一条，可整段粘贴）", color = AppColors.muted, fontSize = 12.sp)
        }
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = rulesText, onValueChange = { rulesText = it },
            modifier = Modifier.fillMaxWidth().height(150.dp),
            placeholder = { Text("例如：\n晚上十一点后，有人敲门请数到七再开\n穿白大褂的人不会对你笑，笑的那个不是", color = AppColors.muted, fontSize = 12.sp) },
            textStyle = LocalTextStyle.current.copy(color = Color(0xFFF0E6E6), fontSize = 13.sp, lineHeight = 20.sp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = AppColors.red, unfocusedBorderColor = Color(0xFF4A3745)),
        )
        Spacer(Modifier.height(6.dp))
        Row {
            OutlinedButton(onClick = {
                if (!inspiring) {
                    inspiring = true
                    val shuffled = inspireLines.shuffled().take(4)
                    rulesText = (if (rulesText.isNotBlank()) rulesText + "\n" else "") + shuffled.joinToString("\n")
                    inspiring = false
                }
            }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) { Text("✦ 给我几条灵感", fontSize = 12.sp) }
            Spacer(Modifier.width(6.dp))
            OutlinedButton(onClick = { rulesText = "" }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) { Text("清空", fontSize = 12.sp) }
        }
        Spacer(Modifier.height(8.dp))
        Row {
            RadioButton(selected = !replaceMode, onClick = { replaceMode = false })
            Text("保留场景基础守则，追加我的规则", color = Color(0xFFCFC4D0), fontSize = 12.sp, modifier = Modifier.padding(start = 2.dp, top = 2.dp))
        }
        Row {
            RadioButton(selected = replaceMode, onClick = { replaceMode = true })
            Text("完全使用我写的规则（至少 3 条）", color = Color(0xFFCFC4D0), fontSize = 12.sp, modifier = Modifier.padding(start = 2.dp, top = 2.dp))
        }

        Spacer(Modifier.height(14.dp))
        Text("3. 玩法类型", color = Color(0xFFE8D9D9), fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Text("（三种玩法独立分开）", color = AppColors.muted, fontSize = 11.sp, modifier = Modifier.padding(start = 6.dp))
        Spacer(Modifier.height(6.dp))
        listOf(
            "adventure" to "灵异冒险（探索解谜）——搜房间、验规则、找漏洞逃生",
            "judge" to "狼人杀审判（身份推理）——开局即入夜，互指认投票放逐『它』",
            "duel" to "当面对抗（迷你博弈）——每夜与随机 AI 剪刀石头布/摇骰/翻牌",
        ).forEach { (mode, desc) ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier
                .fillMaxWidth().padding(vertical = 2.dp)
                .clickable { gameMode = mode }
                .background(if (gameMode == mode) Color(0xFF28161D) else Color(0xFF19141C),
                    RoundedCornerShape(6.dp))
                .padding(10.dp)) {
                RadioButton(selected = gameMode == mode, onClick = { gameMode = mode })
                Text(desc, color = if (gameMode == mode) Color(0xFFF2D2D2) else Color(0xFFCFC4D0),
                    fontSize = 12.sp, lineHeight = 16.sp)
            }
        }
        Spacer(Modifier.height(12.dp))
        Text("4. 异常协议参数", color = Color(0xFFE8D9D9), fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("规则污染：", color = Color(0xFFD5CBD6), fontSize = 13.sp)
            listOf("mixed" to "真假混杂", "pure" to "纯净怪谈").forEach { (v, label) ->
                FilterChip(selected = corruption == v, onClick = { corruption = v }, label = { Text(label, fontSize = 12.sp) })
                Spacer(Modifier.width(6.dp))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("存活夜数：", color = Color(0xFFD5CBD6), fontSize = 13.sp)
            listOf(3 to "3 夜", 4 to "4 夜", 5 to "5 夜").forEach { (v, label) ->
                FilterChip(selected = nights == v, onClick = { nights = v }, label = { Text(label, fontSize = 12.sp) })
                Spacer(Modifier.width(6.dp))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("难度：", color = Color(0xFFD5CBD6), fontSize = 13.sp)
            listOf("normal" to "普通（1 异常）", "hard" to "高危（2 异常）").forEach { (v, label) ->
                FilterChip(selected = difficulty == v, onClick = { difficulty = v }, label = { Text(label, fontSize = 12.sp) })
                Spacer(Modifier.width(6.dp))
            }
        }

        Spacer(Modifier.height(10.dp))
        if (statsText.isNotEmpty()) {
            val ki = repo.killIntent()
            Text("🗂 执笔人战绩档案 · $statsText", color = Color(0xFFC5AB77), fontSize = 11.sp, lineHeight = 16.sp)
            Spacer(Modifier.height(4.dp))
            Text(
                "🔪 执笔人杀意 Lv.${ki.level}「${ki.title}」——${ki.quote}",
                color = when (ki.level) { 3 -> Color(0xFFE04848); 2 -> AppColors.gold; else -> AppColors.muted },
                fontSize = 11.sp, lineHeight = 16.sp,
            )
            Spacer(Modifier.height(8.dp))
        }
        Text(modelStatus, color = AppColors.muted, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            FilterChip(
                selected = autoMode,
                onClick = { autoMode = !autoMode },
                label = { Text("🤖 AI 全自动观战：给出规则后由 AI 自己探索/抉择/投票", fontSize = 11.sp) })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilterChip(
                selected = narrativeMode,
                onClick = { narrativeMode = !narrativeMode },
                label = { Text("✍ 叙事引擎：执笔人实时生成遭遇，AI 像真人一样自由行动", fontSize = 11.sp) })
        }
        Text(if (autoMode) "观战模式说明：开局后你无需任何操作，AI 决策器替你移动、遭遇抉择（走模型推理）并投票，直到终局。可随时暂停或接管手动。" else "默认手动模式：你一步步探索与投票。",
            color = AppColors.muted, fontSize = 11.sp, modifier = Modifier.padding(vertical = 4.dp))
        Button(
            onClick = {
                val rules = rulesText.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
                onStart(selected, rules, replaceMode, corruption, nights, difficulty, autoMode, narrativeMode, gameMode)
            },
            modifier = Modifier.fillMaxWidth().height(54.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF9E2626)),
            shape = RoundedCornerShape(7.dp),
        ) { Text("推 开 那 扇 门", fontSize = 17.sp, fontWeight = FontWeight.Bold, letterSpacing = 6.sp) }
        Spacer(Modifier.height(8.dp))
        Text("没有连接本地大模型也能直接玩：系统会为每个角色启用不同的离线人格。有模型时会自动调用本地真模型。",
            color = AppColors.muted, fontSize = 11.sp)
    }
}
