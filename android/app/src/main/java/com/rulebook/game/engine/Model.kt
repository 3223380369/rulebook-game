package com.rulebook.game.engine

/** 引擎数据模型（v2.0 原生重构：进程内数据类，无 JSON 中间层） */

enum class RuleStatus { UNKNOWN, TRUE, FALSE }

data class Rule(
    val id: String,
    val num: Int,
    val text: String,
    val tags: List<String>,
    val polarity: String,          // taboo | mandatory | neutral
    val isTrue: Boolean,
    var publicStatus: RuleStatus = RuleStatus.UNKNOWN,
    var hintTrue: Boolean? = null,
)

data class Room(
    val id: String,
    val name: String,
    val desc: String,
    var searchedThisTurn: Boolean = false,
    var exploredThisTurn: Boolean = false,
    var exploreFull: Boolean = false,
)

data class EventOption(val id: String, val label: String)

data class PendingEvent(
    val title: String,
    val desc: String,
    val ruleId: String?,           // null = 无对应规则
    val options: List<EventOption>,
)

data class LogEntry(
    val id: Int,
    val turn: Int,
    val phase: String,
    val kind: String,              // system|rule|narration|story|event|chat|vote
    val text: String,
    val speaker: String?,
    val modelTag: String?,
    val time: String,
    val reveal: Boolean = false,
)

data class AiPlayer(
    val id: String,
    val name: String,
    val slot: String,
    val persona: String,
    val isAnomaly: Boolean,
    var alive: Boolean = true,
    var status: String = "在场",
    var revealedRole: String? = null,
    val beliefs: MutableList<String>,
    val suspicion: MutableMap<String, Double>,
    var marked: Boolean = false,
    val memory: MutableList<String> = mutableListOf(),      // v2.0.6：观察记忆流
    val pastSpeeches: MutableList<String> = mutableListOf(), // v2.0.6：防复读
)

data class GameResult(
    val win: Boolean,
    val title: String,
    val text: String,
    val truths: List<Triple<Int, String, Boolean>>, // num, text, isTrue
    val anomalies: List<String>,
    val escapeHint: String? = null,   // v2.0.4：执笔人的逃生漏洞揭晓
    val scriptSource: String? = null, // 剧本来源（执笔人模型 / 程序化锻造）
)

data class AiCardView(
    val id: String,
    val name: String,
    val slot: String,
    val alive: Boolean,
    val status: String,
    val revealedRole: String?,
    val model: String,
    val provider: String,
    val health: String,
    val personaShort: String,
    val suspicionAvg: Double = 0.0,   // v2.0.7：被其他 AI 怀疑的均值（贝叶斯嫌疑可视化）
)

data class RoomView(
    val room: Room,
)

/** v2.3：当面对抗轮视图（RPS=剪刀石头布 / dice=摇骰比大小 / card=抽牌比大小） */
data class DuelView(
    val opponentId: String,
    val opponentName: String,
    val kind: String,          // rps | dice | card
    val canPick: Boolean,
)

data class PublicState(
    val id: String,
    val title: String,
    val scenarioName: String,
    val tagline: String,
    val turn: Int,
    val maxTurns: Int,
    val phase: String,
    val busy: Boolean,
    val busyLabel: String,
    val san: Int,
    val maxSan: Int,
    val clues: Int,
    val inventory: List<String>,
    val currentRoom: String,
    val currentRoomName: String,
    val rooms: List<Room>,
    val rules: List<Rule>,
    val aiPlayers: List<AiCardView>,
    val pendingEvent: PendingEvent?,
    val votes: Map<String, String>,
    val voteReasons: Map<String, String>,
    val logs: List<LogEntry>,
    val can: Map<String, Boolean>,
    val result: GameResult?,
    val nAnomalyTotal: Int,
    val nAnomalyAlive: Int,
    val modelSummary: String,
    val godView: Boolean = false,           // v2.0.11：上帝视角（观战模式）
    val duel: DuelView? = null,             // v2.3：当面对抗轮
    val gameMode: String = "adventure",     // v2.3：玩法类型 adventure|judge|duel
    val anomalyIds: List<String> = emptyList(), // 上帝视角下直接暴露的异常者名单
)

data class Action(
    val type: String,              // move|explore|choose|search|use_item|speak|end_explore|vote
    val room: String? = null,
    val option: String? = null,
    val item: String? = null,
    val text: String? = null,
    val target: String? = null,
)

/** v2.3.9 PR-3：阶段状态机（sealed——when 穷尽编译期检查，PhaseHandler 蓝图第 3 步） */
sealed class GamePhase {
    object Explore : GamePhase()
    object Judge : GamePhase()
    object Ended : GamePhase()

    companion object {
        fun from(s: String): GamePhase = when (s) {
            "explore" -> Explore
            "judge" -> Judge
            else -> Ended
        }
        fun toS(p: GamePhase): String = when (p) {
            Explore -> "explore"; Judge -> "judge"; Ended -> "ended"
        }
    }
}

/** 引擎异常：由 UI 层捕获展示 */
class GameException(message: String) : Exception(message)
