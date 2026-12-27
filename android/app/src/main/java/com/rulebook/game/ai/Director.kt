package com.rulebook.game.ai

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
                    .replace("{recent_logs}", context.recentLogs.takeLast(8).joinToString("\n"))
                    .replace("{memory}", p.memory.takeLast(5).joinToString("\n").ifEmpty { "（你还没记住什么具体的事）" })
                    .replace("{past}", p.pastSpeeches.takeLast(3).joinToString("；").ifEmpty { "（你还没开过口）" })
                var extra = ""
                if (p.isAnomaly) {
                    extra += "\n【隐藏身份确认】你体内有东西在清醒——你【就是异常】，严格执行规则 3 的误导策略，但伪装好自己。\n"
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
)
