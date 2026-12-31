package com.rulebook.game.ai

import com.rulebook.game.llm.LlmException
import com.rulebook.game.llm.Providers
import com.rulebook.game.llm.SlotConfig
import com.rulebook.game.llm.ChatMessage
import com.rulebook.game.engine.Action
import kotlin.math.max
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** 多角色 AI 调度：并行调用不同本地模型、主持人播报、投票 JSON 解析与超时降级
 *  （完整迁移自 app/ai/director.py，asyncio.gather → Kotlin 协程 awaitAll） */
class Director(private val config: com.rulebook.game.data.AppConfig) {

    data class SlotStatus(val lastCall: String, val healthy: Boolean)
    val slotStatus = ConcurrentHashMap<String, SlotStatus>()

    fun slots(): MutableMap<String, SlotConfig> = config.slots

    private suspend fun gen(slot: String, messages: List<ChatMessage>): String = withContext(Dispatchers.IO) {
        val sc = slots()[slot] ?: return@withContext ""
        if (sc.provider == "mock") return@withContext ""
        val t0 = System.currentTimeMillis()
        try {
            val (txt, modelTag) = Providers.chatOnce(sc, messages, config.rawGlobal)
            val cost = (System.currentTimeMillis() - t0) / 1000.0
            slotStatus[slot] = SlotStatus("$modelTag · ${"%.1f".format(cost)}s · 真实模型", true)
            txt.ifEmpty { throw LlmException("模型返回了空内容") }
        } catch (e: Exception) {
            val reason = (e.message?.trim() ?: e.javaClass.simpleName).take(48)
            slotStatus[slot] = SlotStatus("离线兜底（$reason）", false)
            ""
        }
    }

    /** 并行让多个角色发言；失败自动落回离线人格 */
    suspend fun speakBatch(
        players: List<com.rulebook.game.engine.AiPlayer>,
        rules: List<com.rulebook.game.engine.Rule>,
        context: SpeakContext,
    ): Map<String, String> = coroutineScope {
        players.map { p ->
            async {
                val persona = Prompts.SURVIVOR_PERSONAS[p.slot] ?: "幸存者"
                val task = Prompts.NORMAL_TASK_TEMPLATE
                    .replace("{belief_rules}", beliefText(rules, p.beliefs))
                    .replace("{recent_logs}", clampList(context.recentLogs, ctxBudget() / 2).takeLast(8).joinToString("\n"))
                    .replace("{memory}", p.memory.takeLast(5).joinToString("\n").ifEmpty { "（你还没记住什么具体的事）" })
                    .replace("{past}", p.pastSpeeches.takeLast(3).joinToString("；").ifEmpty { "（你还没开过口）" })
                var extra = ""
                if (p.isAnomaly) {
                    extra += "\n【隐藏身份确认】你体内有东西在清醒——你【就是异常】，严格执行规则 3 的误导策略，但伪装好自己。\n"
                    // v2.2.1：执笔人密令（角色支线——由执笔人模型为本局异常者量身下达）
                    context.directives[p.id]?.let { extra += "\n【执笔人密令】$it\n" }
                }
                if (context.playerSpeech.isNotBlank()) {
                    extra += "\n【刚刚人类玩家对大家说】：${context.playerSpeech.take(200)}\n请优先回应玩家的话。"
                }
                val msgs = listOf(
                    ChatMessage("system", persona + "\n" + task + extra),
                    ChatMessage("user", "轮到你开口了，按格式直接说话："),
                )
                var txt = gen(p.slot, msgs)
                if (txt.isNotEmpty()) {
                    // 去掉小模型偶发加上的「林晚：」等名字前缀
                    txt = Regex("^\\s*${Regex.escape(p.name)}\\s*[:：]\\s*").replace(txt, "").trim()
                }
                if (txt.isEmpty()) txt = MockBrain.speak(p, rules, context.beat, context.seed, context.suspects, context.lastPlayerEvent)
                // v2.0.6：发言存档供防复读
                if (txt.isNotEmpty()) {
                    synchronized(p.pastSpeeches) {
                        p.pastSpeeches.add(txt.take(60))
                        while (p.pastSpeeches.size > 6) p.pastSpeeches.removeAt(0)
                    }
                }
                p.id to txt.take(220)
            }
        }.awaitAll().toMap()
    }

    suspend fun narrate(summaryPrompt: String, fallback: String): String {
        val msgs = listOf(ChatMessage("system", Prompts.HOST_PROMPT), ChatMessage("user", summaryPrompt))
        val txt = gen("host", msgs)
        return txt.take(240).ifEmpty { fallback }
    }

    /** AI 投票：解析 JSON {"vote": 编号, "reason": "..."}，失败落回 mock_vote */
    suspend fun vote(
        p: com.rulebook.game.engine.AiPlayer,
        candidates: List<Triple<String, String, Boolean>>,
        rules: List<com.rulebook.game.engine.Rule>,
        context: SpeakContext,
    ): Pair<String, String> = coroutineScope {
        val aliveCands = candidates.filter { it.first != p.id }
        val candStr = aliveCands.mapIndexed { i, c -> "${i + 1}. ${c.second}" }.joinToString("\n")
        val task = Prompts.VOTE_TASK_TEMPLATE
            .replace("{persona}", (Prompts.SURVIVOR_PERSONAS[p.slot] ?: "幸存者").split("，")[0])
            .replace("{belief_rules}", beliefText(rules, p.beliefs))
            .replace("{recent_logs}", context.recentLogs.takeLast(8).joinToString("\n"))
            .replace("{candidates}", candStr)
        val sysP = "你在投票环节。严格只输出 JSON，不要多余文字。" +
            (if (p.isAnomaly) "\n记住你是异常，请投给一个看起来最清醒、最有威胁的正常人，理由要像普通人怀疑对方。" else "")
        val txt = gen(p.slot, listOf(ChatMessage("system", sysP), ChatMessage("user", task)))
        if (txt.isNotEmpty()) {
            val m = Regex("\\{.*?\\}", RegexOption.DOT_MATCHES_ALL).find(txt)
            if (m != null) {
                try {
                    val obj = org.json.JSONObject(m.value)
                    val voteRaw = obj.opt("vote")
                    if (voteRaw is Number) {
                        val idx = voteRaw.toInt() - 1
                        if (idx in aliveCands.indices) {
                            return@coroutineScope aliveCands[idx].first to obj.optString("reason", "直觉").take(50)
                        }
                    }
                    val s = voteRaw?.toString()?.lowercase()
                    if (s in listOf("0", "skip", "跳过")) {
                        return@coroutineScope "skip" to obj.optString("reason", "再观察").take(50)
                    }
                } catch (_: Exception) {
                }
            }
        }
        MockBrain.mockVote(p, candidates, p.suspicion, context.seed, context.turn)
    }

    /** v2.0.5：执笔人每夜干预——「它」用专属模型以第一人称播报今晚在暗处做了什么。
     *  模型失败/离线返回 null（引擎落回模板叙述）。 */
    suspend fun gmNightNarrate(briefs: List<String>, turn: Int): String? {
        val slot = slots()["scriptwriter"] ?: return null
        if (slot.provider == "mock") return null
        val sys = ("你是规则怪谈的幕后执笔人「它」，就是写下墙上守则的那个存在。" +
            "用不超过110字的冷峻第一人称旁白，描述今晚你在暗处的动作与观察。" +
            "直接输出旁白正文，不要复述要点原文，不要剧透谁是异常，要让读者感到你无处不在。")
        val user = "第 $turn 夜发生的事件要点：\n" + briefs.joinToString("\n") { "- ${it.take(70)}" }
        val txt = gen("scriptwriter", listOf(ChatMessage("system", sys), ChatMessage("user", user)))
        return txt.take(200).ifEmpty { null }
    }

    /** v2.2.2 上下文预算器：按 llamaCtxSize 计算单段可用字符预算（中文≈1.8字符/token，
     *  安全系数 0.55 覆盖系统提示与输出余量）。超限从尾部裁剪。 */
    private fun ctxBudget(): Int =
        max(600, (com.rulebook.game.engine.Tunables.llamaCtxSize * 1.8 * 0.55).toInt())

    private fun clamp(text: String, chars: Int): String =
        if (text.length <= chars) text else text.take(chars) + "…"

    private fun clampList(list: List<String>, budget: Int): List<String> {
        val out = mutableListOf<String>()
        var used = 0
        for (item in list.asReversed()) { // 从最新往回拿
            val piece = item.take(budget / 4)
            if (used + piece.length > budget && out.isNotEmpty()) break
            out.add(0, piece)
            used += piece.length
        }
        return out
    }

    /** v2.2.5：反思机制（Generative Agents）——每 3 夜对记忆流做一次反思，产出"局势理解"。
     *  反思文本写入角色 memory 顶部，后续发言会引用自己的反思结论。 */
    suspend fun reflect(p: com.rulebook.game.engine.AiPlayer, rules: List<com.rulebook.game.engine.Rule>, context: SpeakContext): String {
        // 先试 LLM：基于记忆流+嫌疑做归纳
        val slot = slots()[p.slot]
        if (slot != null && slot.provider != "mock" && (slotStatus[p.slot]?.healthy ?: true)) {
            val memText = p.memory.takeLast(8).joinToString("\n")
            val susText = p.suspicion.entries.sortedByDescending { it.value }.take(3)
                .joinToString("；") { "${it.key}:${"%.1f".format(it.value)}分" }
            try {
                val (txt, _) = Providers.chatOnce(slot, listOf(
                    ChatMessage("system", "你是${p.persona.split("。")[0]}。基于下面的事件记忆与你对各人的怀疑度，写一句不超过 50 字的局势反思（你怀疑谁、为什么、下一步打算）。只输出反思正文。"),
                    ChatMessage("user", "事件记忆：\n$memText\n\n怀疑度：$susText")), config.rawGlobal)
                if (txt.isNotEmpty()) return txt.take(50)
            } catch (_: Exception) {}
        }
        // 启发式兜底：结合嫌疑排序与已验证规则
        val top = p.suspicion.entries.filter { it.key != p.id }.maxByOrNull { it.value }
        val verified = rules.filter { it.publicStatus != com.rulebook.game.engine.RuleStatus.UNKNOWN }
        val nameOfTop = top?.let { "P${it.key.removePrefix("P").toIntOrNull() ?: 0}" } ?: ""
        return buildString {
            append("冷静下来想想：已确认 ${verified.size} 条规则真假")
            if (top != null) append("，我对 $nameOfTop 的怀疑最大（${"%.1f".format(top.value)} 分）")
            append("。接下来")
            append(if (p.isAnomaly) "要更小心地不带别人注意。" else "盯紧最可疑的人，同时别乱碰没验证过的规则。")
        }
    }

    /** v2.1 跳1：GM 生成开放式局面 */
    suspend fun gmScene(sceneFrame: String, room: String, people: String, verified: String, recent: List<String>): String? {
        val slot = slots()["scriptwriter"] ?: return null
        if (slot.provider == "mock") return null
        val task = Prompts.GM_SCENE_TEMPLATE
            .replace("{scene}", sceneFrame).replace("{room}", room)
            .replace("{people}", people).replace("{verified}", verified).replace("{recent}", recent.takeLast(4).joinToString("；"))
        val b = ctxBudget()
        val txt = gen("scriptwriter", listOf(ChatMessage("system", Scriptwriter.GM_PROMPT.take(200)),
            ChatMessage("user", clamp(task, b))))
        return txt.take(200).ifEmpty { null }
    }

    /** v2.1 跳2：角色自由行动意图 */
    suspend fun freeAct(p: com.rulebook.game.engine.AiPlayer, scene: String, rules: List<com.rulebook.game.engine.Rule>): String {
        val slot = slots()[p.slot] ?: return ""
        if (slot.provider == "mock") return ""
        val task = Prompts.FREE_ACT_TEMPLATE
            .replace("{persona}", p.persona.split("。")[0])
            .replace("{scene}", scene.take(150))
            .replace("{memory}", p.memory.takeLast(4).joinToString("；").ifEmpty { "（暂无）" })
        val txt = gen(p.slot, listOf(ChatMessage("system", clamp(task, ctxBudget())),
            ChatMessage("user", "轮到你行动了：")))
        return txt.take(60).ifEmpty { "" }
    }

    /** v2.1 跳2：并行收集 AI 自由行动意图。v2.2.6 频控：每轮只让 2~3 名 AI 走真模型，
     *  其余标记为"安静活动"——单局模型调用从每轮 5 次降到 2~3 次，避免小模型长时间阻塞。 */
    suspend fun freeActBatch(players: List<com.rulebook.game.engine.AiPlayer>, scene: String, rules: List<com.rulebook.game.engine.Rule>): List<Pair<String, String>> = coroutineScope {
        val llmEnabled = players.filter { p -> (slots()[p.slot]?.provider ?: "mock") != "mock" }
        val chosen = if (llmEnabled.size > 3) llmEnabled.shuffled().take(3) else llmEnabled
        val mockCount = kotlin.math.max(0, players.size - chosen.size)
        val results = chosen.map { p -> async { p.id to freeAct(p, scene, rules) } }.awaitAll().filter { it.second.isNotEmpty() }
        if (mockCount > 0) results + ("others" to "其余 $mockCount 名幸存者安静地各自活动，没有明显的举动。") else results
    }

    /** v2.1 跳2b：意图 → 引擎命令（解析失败由调用方启发式兜底） */
    suspend fun parseIntent(intent: String, rooms: List<String>, items: List<String>): Action {
        val slot = slots()["scriptwriter"]
        if (slot != null && slot.provider != "mock") {
            val task = Prompts.PARSE_INTENT_TEMPLATE
                .replace("{intent}", intent)
                .replace("{rooms}", rooms.joinToString("/"))
                .replace("{items}", items.joinToString("/").ifEmpty { "无" })
            val txt = gen("scriptwriter", listOf(ChatMessage("system", "只输出 JSON。"), ChatMessage("user", task)))
            val obj = Regex("\\{.*?\\}", RegexOption.DOT_MATCHES_ALL).find(txt)?.let { org.json.JSONObject(it.value) }
            if (obj != null) {
                val cmd = obj.optString("cmd")
                return when (cmd) {
                    "move" -> Action(type = "move", room = obj.optString("room"))
                    "explore" -> Action(type = "explore")
                    "search" -> Action(type = "search")
                    "use_item" -> Action(type = "use_item", item = obj.optString("item"))
                    "speak" -> Action(type = "speak", text = obj.optString("text"))
                    else -> Action(type = "stay")
                }
            }
        }
        return Action(type = "stay")
    }

    /** v2.1 跳3：GM 结算（叙事 + SAN delta，数值由引擎钳制） */
    suspend fun gmResolve(scene: String, actions: List<Pair<String, String>>): Triple<String, List<Pair<String, Int>>, String?>? {
        val slot = slots()["scriptwriter"] ?: return null
        if (slot.provider == "mock") return null
        val sys = "你是规则怪谈的幕后执笔人。根据局面与在场者的行动，写 120 字内的结算叙事（谁做了什么、发生了什么、谁受惊/得利）。" +
            "同时给出 SAN 变化。只输出 JSON：" +
            "格式示例：{'narration':'结算正文...','deltas':[{'id':'me 或 P1..P5','delta':-12到10}],'reveal_num':规则编号或null}"
        val actLines = clampList(actions.map { "${it.first}: ${it.second.take(60)}" }, ctxBudget())
        val user = clamp("局面：$scene\n在场者行动：\n" + actLines.joinToString("\n"), ctxBudget())
        val txt = gen("scriptwriter", listOf(ChatMessage("system", sys), ChatMessage("user", user)))
        val obj = Regex("\\{.*\\}", RegexOption.DOT_MATCHES_ALL).find(txt)?.let { org.json.JSONObject(it.value) } ?: return null
        val narration = obj.optString("narration")
        if (narration.isEmpty()) return null
        val deltas = mutableListOf<Pair<String, Int>>()
        val arr = obj.optJSONArray("deltas")
        if (arr != null) for (i in 0 until arr.length()) {
            val d = arr.getJSONObject(i)
            deltas.add(d.optString("id") to d.optInt("delta", 0))
        }
        val reveal = obj.opt("reveal_num")?.toString()?.toIntOrNull()
        return Triple(narration, deltas, reveal?.toString())
    }

    /** v2.3.7 PR-1：AI 投票生成（从 GameEngine.vote 抽出为可测试入口）。
     *  策略：异常者/深度怀疑玩家的 AI 可能投玩家（概率启发式），否则走 vote()（LLM→mock 兜底）。
     *  返回与 aliveAis 顺序对应的 (targetId, reason) 列表。 */
    suspend fun collectAiVotes(
        players: List<com.rulebook.game.engine.AiPlayer>,
        candidates: List<Triple<String, String, Boolean>>,   // 含 "me"（玩家）
        rules: List<com.rulebook.game.engine.Rule>,
        context: SpeakContext,
        rng: java.util.Random,
    ): List<Pair<String, String>> = coroutineScope {
        players.map { p ->
            async {
                val susMe = p.suspicion["me"] ?: 0.0
                if ((p.isAnomaly && rng.nextDouble() < 0.28) || (susMe >= 3 && rng.nextDouble() < 0.6)) {
                    "me" to listOf(
                        "刚才那个试探反应太奇怪了，我怀疑你被污染了。",
                        "大家都在守规矩，只有他一直在赌，我觉得不对劲。",
                        "对不起，但我真觉得他从刚才起就不太像正常人了。",
                    ).let { l -> l[rng.nextInt(l.size)] }
                } else {
                    // 与 PC 端口径一致：模型投票候选只给 AI，玩家不进入模型可投票列表，
                    // 只有「异常/深度怀疑玩家」的启发式分支才会投 me
                    vote(p, candidates.filter { it.first != "me" }, rules, context)
                }
            }
        }.awaitAll()
    }

    /** v2.3.8 PR-2：叙事回合封装（PhaseHandler 蓝图第 2 步）——GM 局面 + AI 意图收集 + 意图翻译。
     *  @return BeatResult(局面文本, AI 行动叙事行, 玩家建议行动意图)；GM/mock 失败时局面走兜底文本、意图为空。 */
    data class BeatResult(val scene: String, val aiEntries: List<Triple<String, String, String>>, val suggestedPlayerIntent: String)

    suspend fun narrativeBeat(
        sceneFrame: String, room: String, people: String,
        players: List<com.rulebook.game.engine.AiPlayer>,
        rules: List<com.rulebook.game.engine.Rule>,
        verified: String, recent: List<String>,
        memoryOf: (com.rulebook.game.engine.AiPlayer) -> String,
        inventory: List<String>, roomsForParse: List<String>,
    ): BeatResult {
        val scene = gmScene(sceneFrame, room, people, verified, recent)
            ?: "你在$room 驻足，空气骤然沉了下来——有什么东西正在注视着你们。"
        val acts = freeActBatch(players, scene, rules)
        val entries = mutableListOf<Triple<String, String, String>>()
        for ((pid, intent) in acts) {
            val cmd = parseIntent(intent, roomsForParse, inventory)
            when (cmd.type) {
                "speak" -> entries.add(Triple(pid, intent, "speak:${cmd.text ?: intent}"))
                "search", "explore", "use_item" -> entries.add(Triple(pid, intent, "act:${cmd.type}"))
                else -> entries.add(Triple(pid, intent, "act:misc"))
            }
        }
        return BeatResult(scene, entries, "")
    }

    private fun beliefText(rules: List<com.rulebook.game.engine.Rule>, belIds: List<String>): String {
        val lines = rules.filter { belIds.contains(it.id) }.map { "- 第${it.num}条：${it.text}" }
        return lines.joinToString("\n").ifEmpty { "（你只记得大家都很危险，没记住具体条目）" }
    }
}

/** 发言/投票上下文（对应 director.py 的 context dict） */
data class SpeakContext(
    val beat: Int,
    val turn: Int,
    val seed: Long,
    val recentLogs: List<String>,
    val suspects: List<String>,
    val lastPlayerEvent: String = "",
    val playerSpeech: String = "",
    val directives: Map<String, String> = emptyMap(), // v2.2.1：异常者 GM 密令（id -> 指令）
)
