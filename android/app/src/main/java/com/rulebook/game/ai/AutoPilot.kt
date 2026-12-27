package com.rulebook.game.ai

import com.rulebook.game.llm.Providers
import com.rulebook.game.llm.ChatMessage
import com.rulebook.game.data.AppRepository
import com.rulebook.game.engine.Action
import com.rulebook.game.engine.GameException
import com.rulebook.game.engine.PublicState
import com.rulebook.game.engine.RuleStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.random.Random

/** 全自动观战模式（AutoPilot）：玩家给出规则后，由 AI 决策器接管玩家角色，
 *  自己移动/探索/遭遇抉择/发言/投票，直到终局。
 *  决策策略：遭遇抉择与投票走 LLM（可由任意槽位模型驱动），失败自动落回确定性启发式；
 *  移动/搜查走低价值启发式以节省推理次数。全程可暂停/调速。 */
class AutoPilot(
    private val repo: AppRepository,
    private val gameId: String,
    @Volatile var speedMs: Long = 1200,
    private val explicitDecisionSlot: String = "",  // v2.3.2 重命名：显式传入优先，否则读全局 autoDecisionSlot
    private val onTick: (PublicState) -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile var running = false
        private set
    @Volatile var paused = false
    private var decisionSlot: String = "survivor_1"
    @Volatile var narrative = false // v2.1：叙事模式
    private var job: Job? = null
    private val rng = Random(System.nanoTime())

    fun start(scope: CoroutineScope) {
        if (running) return
        running = true
        paused = false
        decisionSlot = explicitDecisionSlot.ifEmpty { repo.config.autoDecisionSlot }
        // v2.0.11：观战 = 上帝视角（全知异常者与规则真伪）
        try {
            repo.game(gameId)?.godView = true
            repo.game(gameId)?.narrativeMode = narrative
        } catch (_: Throwable) {}
        job = scope.launch(Dispatchers.Default) { run() }
    }

    fun stop() {
        running = false
        job?.cancel()
        job = null
    }

    private suspend fun run() {
        try {
            var beat = 0
            while (running) {
                if (paused) { delay(300); continue }
                val g = repo.game(gameId) ?: throw GameException("游戏不存在")
                val st = g.toPublic()
                if (st.result != null) { onTick(st); break }
                val act = decide(st, beat)
                val newState = repo.handleAction(gameId, act)
                onTick(newState)
                beat++
                if (newState.result != null) break
                delay(speedMs)
            }
        } catch (e: Exception) {
            if (running) onError("自动模式中断：${e.message?.take(100)}")
        } finally {
            running = false
        }
    }

    /** 决策核心：把当前局势转成下一步 Action */
    private suspend fun decide(st: PublicState, beat: Int): Action {
        // v2.1：叙事模式下自由行动——像真人一样决定做什么，由引擎翻译执行
        // v2.3：当面对抗模式——对决时 AI 决策出招
        if (st.gameMode == "duel" && st.duel != null && st.duel!!.canPick) return decideDuel(st.duel!!.kind)
        if (narrative) {
            if (st.phase == "explore") {
                // v2.3.8 PR-2 修复：叙事模式必须先触发 explore（GM 局面生成器）再自由行动，
                // 且每 3 轮后入夜——否则局面永不生成、夜永不推进（此前两个缺陷互相掩盖）
                if (beat % 3 == 0 && st.can["explore"] == true) {
                    repo.handleAction(gameId, Action(type = "explore"))
                }
                if (beat % 3 == 2 && st.can["end_explore"] == true) return Action(type = "end_explore")
                return decideFree(st)
            }
            if (st.phase == "judge") return decideVote(st)
        }
        return when (st.phase) {
            "explore" -> when {
                st.pendingEvent != null -> decideEvent(st)
                st.can["search"] == true && beat % 3 == 2 -> Action(type = "search")
                st.can["explore"] == true -> {
                    // 优先移动到还没探索满的房间（move 为中间步骤，不再单独 onTick——防 UI 重组风暴乱跳）
                    val target = st.rooms.shuffled(rng).firstOrNull { !it.exploreFull && it.id != st.currentRoom }?.id
                        ?: st.currentRoom
                    if (target != st.currentRoom) {
                        repo.handleAction(gameId, Action(type = "move", room = target))
                    }
                    Action(type = "explore")
                }
                else -> Action(type = "end_explore")
            }
            "judge" -> decideVote(st)
            else -> Action(type = "end_explore") // ended 等由外层退出
        }
    }

    /** 遭遇抉择：走 LLM（结合玩家已验证的规则真伪），失败落启发式 */
    /** v2.1：自由行动意图（像真人一样活动）——LLM 生成意图，引擎 parseIntent 翻译执行 */
    private suspend fun decideFree(st: PublicState): Action {
        val slot = repo.config.slots[decisionSlot] ?: return Action(type = "free", text = "我原地观察四周")
        if (slot.provider == "mock") {
            return Action(type = "free", text = "我在${st.currentRoomName}警惕地观察四周动静")
        }
        val scene = st.logs.lastOrNull { it.kind == "event" && it.text.startsWith("【局面】") }?.text?.takeLast(120) ?: "${st.currentRoomName}的空气异常沉重"
        return try {
            val (txt, _) = Providers.chatOnce(slot,
                listOf(
                    ChatMessage("system", "你是规则怪谈中的求生者。根据情境像真人一样决定你此刻的行动（移动/搜查/使用物品/说话/观察）。只输出行动意图一句话。"),
                    ChatMessage("user", "情境：$scene\n你所在：${st.currentRoomName}\n随身：${st.inventory.joinToString("/").ifEmpty { "空" }}")),
                repo.config.rawGlobal)
            Action(type = "free", text = txt.take(60).ifEmpty { "我警惕地观察四周" })
        } catch (_: Exception) { Action(type = "free", text = "我警惕地观察四周") }
    }

    /** v2.3：对决出招（RPS 试模型，失败/骰牌随机） */
    private suspend fun decideDuel(kind: String): Action {
        if (kind != "rps") return Action(type = "duel_pick", option = kind, text = (1..6).random().toString())
        val slot = repo.config.slots[decisionSlot] ?: return Action(type = "duel_pick", option = kind, text = listOf("rock", "paper", "scissors")[java.util.Random().nextInt(3)])
        return try {
            val (txt, _) = Providers.chatOnce(slot, listOf(
                ChatMessage("system", "你在与对手玩剪刀石头布。只回答 rock、paper 或 scissors 之一。"),
                ChatMessage("user", "出招。")), repo.config.rawGlobal)
            val pick = txt.trim().lowercase()
            Action(type = "duel_pick", option = kind,
                text = if (pick in listOf("rock", "paper", "scissors")) pick else listOf("rock", "paper", "scissors")[java.util.Random().nextInt(3)])
        } catch (_: Exception) { Action(type = "duel_pick", option = kind, text = listOf("rock", "paper", "scissors")[java.util.Random().nextInt(3)]) }
    }

    private suspend fun decideEvent(st: PublicState): Action {
        val ev = st.pendingEvent!!
        val slot = repo.config.slots[decisionSlot] ?: return heuristicEvent(st)
        if (slot.provider == "mock") return heuristicEvent(st)
        val known = st.rules.filter { it.publicStatus != RuleStatus.UNKNOWN }
            .joinToString("\n") { "第${it.num}条（已确认${if (it.publicStatus == RuleStatus.TRUE) "真" else "假"}）：${it.text.take(40)}" }
        val unknown = st.rules.filter { it.publicStatus == RuleStatus.UNKNOWN }
            .joinToString("\n") { "第${it.num}条（未验证）：${it.text.take(40)}" }
        val opts = ev.options.joinToString("\n") { "${it.id}: ${it.label.take(60)}" }
        val sys = "你是规则怪谈中的求生者。根据已知规则真伪与遭遇情境做出最优抉择。只输出 JSON：{\"option\":\"obey|defy|leave\",\"reason\":\"20字内理由\"}"
        val user = "遭遇：${ev.title}——${ev.desc.take(150)}\n\n已确认规则：\n$known\n\n未验证规则：\n$unknown\n\n可选行动：\n$opts"
        return try {
            val (txt, _) = Providers.chatOnce(slot, listOf(ChatMessage("system", sys), ChatMessage("user", user)), repo.config.rawGlobal)
            val m = Regex("\\{.*?\\}", RegexOption.DOT_MATCHES_ALL).find(txt)
            val obj = m?.let { org.json.JSONObject(it.value) }
            val opt = obj?.optString("option")?.lowercase()
            if (opt in listOf("obey", "defy", "leave") && ev.options.any { it.id == opt }) {
                Action(type = "choose", option = opt)
            } else heuristicEvent(st)
        } catch (_: Exception) { heuristicEvent(st) }
    }

    /** 启发式兜底：已验证真规则→遵守，假规则→反试探，未验证→保守脱离 */
    private fun heuristicEvent(st: PublicState): Action {
        val ev = st.pendingEvent!!
        val rule = st.rules.firstOrNull { it.id == ev.ruleId }
        val pick = when (rule?.publicStatus) {
            RuleStatus.TRUE -> "obey"
            RuleStatus.FALSE -> "defy"
            else -> if (rng.nextDouble() < 0.55) "obey" else "leave"
        }
        val valid = ev.options.any { it.id == pick }
        return Action(type = "choose", option = if (valid) pick else ev.options[0].id)
    }

    /** 审判投票：走 LLM，失败投嫌疑最大者或弃票 */
    private suspend fun decideVote(st: PublicState): Action {
        val alive = st.aiPlayers.filter { it.alive }
        if (alive.isEmpty()) return Action(type = "vote", target = "skip")
        val slot = repo.config.slots[decisionSlot] ?: return heuristicVote(alive)
        if (slot.provider == "mock") return heuristicVote(alive)
        val cands = alive.joinToString("\n") { "${it.id}: ${it.name}（${it.personaShort.take(24)}）" }
        val sys = "你是规则怪谈玩家，正在夜间审判投票。只输出 JSON：{\"vote\":\"编号或skip\",\"reason\":\"20字内\"}"
        val user = "最近记录：\n" + st.logs.takeLast(10).joinToString("\n") { l ->
            "[${l.kind}]${l.speaker?.let { "$it:" } ?: ""}${l.text.take(80)}"
        } + "\n\n候选人：\n$cands\n（你也是被投对象，若证据不足可 skip）"
        return try {
            val (txt, _) = Providers.chatOnce(slot, listOf(ChatMessage("system", sys), ChatMessage("user", user)), repo.config.rawGlobal)
            val obj = Regex("\\{.*?\\}", RegexOption.DOT_MATCHES_ALL).find(txt)?.let { org.json.JSONObject(it.value) }
            val vote: String? = obj?.optString("vote")?.trim()?.lowercase()
            val valid = vote != null && (vote in alive.map { it.id } || vote == "skip")
            if (valid && vote != null) Action(type = "vote", target = vote)
            else heuristicVote(alive)
        } catch (_: Exception) { heuristicVote(alive) }
    }

    private fun heuristicVote(alive: List<com.rulebook.game.engine.AiCardView>): Action =
        Action(type = "vote", target = if (rng.nextDouble() < 0.7) alive.random(rng).id else "skip")
}
