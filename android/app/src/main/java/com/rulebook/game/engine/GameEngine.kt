package com.rulebook.game.engine

import com.rulebook.game.ai.Director
import com.rulebook.game.llm.SlotConfig
import com.rulebook.game.ai.SpeakContext
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 《守则》核心游戏状态机：规则怪谈解谜探索 + AI 幸存者群像 + 夜间规则审判（投票放逐）
 *  （完整迁移自 app/engine/game.py，asyncio → Kotlin 协程） */
class GameEngine(
    req: Map<String, Any?>,
    private val director: Director,
    seedIn: Long? = null,
) {
    val id: String = UUID.randomUUID().toString().replace("-", "").take(10)
    private val cfg get() = director.slots()
    private val seed: Long = seedIn ?: ((req["seed"] as? Number)?.toLong() ?: (1..999999).random().toLong())
    private val rng = Random(seed)

    private val scenario: Scenario
    val title: String
    private val modeLabel = mapOf("explore" to "解谜探索", "judge" to "规则审判", "group" to "幸存者群像")

    private val rules: MutableList<Rule>
    private val maxTurns: Int
    private val difficulty: String
    var turn = 1
        private set
    var phase = "explore" // 字符串接口（UI/存档兼容）
        private set(value) { field = value; phaseState = GamePhase.from(value) }
    /** v2.3.9 PR-3：sealed 阶段状态（引擎内部穷尽分发的唯一事实源） */
    var phaseState: GamePhase = GamePhase.Explore
        private set
    var busy = false
        private set
    var busyLabel = ""
        private set
    var san = 90
        private set
    private val maxSan = 100
    var clues = 0
        private set
    private val inventory = mutableListOf<String>()
    private val rooms = mutableListOf<Room>()
    var currentRoom: String = ""
        private set
    private val searched = mutableMapOf<String, Int>()        // room_id -> turn
    /** v2.3.2 重命名：复合键 data class（原 "turn:room_id" 魔法字符串） */
    data class ExploreKey(val turn: Int, val roomId: String)
    private val roomExplores = mutableMapOf<ExploreKey, Int>() // (夜,房间) -> 已探索次数
    private val usedRuleEvents = mutableListOf<String>()
    private var pendingEvent: PendingEvent? = null
    val logs = mutableListOf<LogEntry>()
    private val votes = mutableMapOf<String, String>()        // 含 "player_done"/"player" 特殊键
    private val voteReasons = mutableMapOf<String, String>()
    var result: GameResult? = null
        private set
    private var beat = 0
    private val aiPlayers = mutableListOf<AiPlayer>()

    @Volatile var godView = false // v2.0.11：观战模式全知视角（由 AutoPilot 开启）
    /** v2.3：玩法类型——adventure(灵异冒险/探索解谜) | judge(狼人杀审判/身份推理) | duel(当面对抗) */
    val gameMode: String = ((req["game_mode"] as? String) ?: "adventure").let {
        if (it in listOf("adventure", "judge", "duel")) it else "adventure"
    }
    private var activeDuel: ActiveDuel? = null // v2.3.1：对抗事实源（原 duel/duelOpponentId/duelKind 三散装字段聚合）
    private var duel: DuelView? = null         // v2.3.1：UI 视图快照（由 activeDuel 派生，结算时同步置空）

    /** v2.3.1：对抗会话聚合状态 */
    data class ActiveDuel(
        val opponentId: String,
        val opponentName: String,
        val kind: String,
    )
    /** v2.1：叙事模式——引擎只持场景框架，遭遇由 GM 实时生成，角色自由行动（CaveBridge 模式） */
    @Volatile var narrativeMode = false
    private val freeActions = mutableListOf<Pair<String, String>>() // actorId -> 行动意图
    private var currentSceneText: String = ""
    private var escapeRuleId: String? = null
    private var escapeHint: String? = null
    private var scriptSource: String? = null
    private var gmRewrites = 0               // v2.0.7：执笔人已改写次数（上限 2）
    private val directivesByPlayer = mutableMapOf<String, String>() // v2.3.1 重命名：异常者 GM 密令（原 _directives）
    val nightMemory = com.rulebook.game.memory.NightMemory() // v2.2：L1/L2 分层记忆
    val lorebook: List<com.rulebook.game.memory.Lorebook.Entry> = mutableListOf()

    init {
        val scId = (req["scenario_id"] as? String) ?: "hospital"
        val overridden = req["scenario_override"] as? com.rulebook.game.ai.Scriptwriter.BuiltScenario
        val base = overridden?.scenario ?: Scenarios.byId(scId)
        escapeHint = overridden?.escapeHint
        scriptSource = overridden?.source
        narrativeMode = (req["narrative_mode"] as? Boolean) == true
        scenario = base
        title = (req["title"] as? String) ?: "${base.name}·怪谈副本"

        val custom = (req["custom_rules"] as? List<*>)?.filterNotNull()?.map { it.toString() }?.filter { it.isNotBlank() } ?: emptyList()
        val mode = (req["custom_rules_mode"] as? String) ?: "append"
        var rawRules = if (mode == "replace" && custom.isNotEmpty()) custom else base.rules + custom
        if (rawRules.isEmpty()) rawRules = base.rules
        val corruptionMode = (req["corruption_mode"] as? String) ?: "mixed"
        rules = RulesEngine.parseRules(rawRules, seed, corruptionMode).toMutableList()

        maxTurns = max(2, min(7, ((req["nights_to_survive"] as? Number)?.toInt() ?: 4)))
        difficulty = (req["difficulty"] as? String) ?: "normal"

        inventory.addAll(base.items.take(2))
        rooms.addAll(base.rooms.map { Room(it.first, it.second, it.third) })
        currentRoom = rooms[0].id

        var nAnomaly = if (difficulty == "hard" || (maxTurns >= 5 && rules.size >= 6)) 2 else 1
        nAnomaly = min(nAnomaly, 3)
        val names = listOf("林晚", "陈默", "老周", "苏叶", "阿凯")
        val slots = listOf("survivor_1", "survivor_2", "survivor_3", "survivor_4", "survivor_5")
        val anoIdx = rng.ints(0, 5).distinct().limit(nAnomaly.toLong()).toArray().toSet()
        val falses = rules.filter { !it.isTrue }.map { it.id }
        val trues = rules.filter { it.isTrue }.map { it.id }
        val allIds = rules.map { it.id }
        for (i in 0 until 5) {
            val isAno = i in anoIdx
            // 信念片段：异常偏向假规则，正常人拿真规则夹杂个别假规则
            val bel = if (isAno) {
                (falses.take(3) + allIds.sample(rng, min(2, allIds.size))).distinct()
            } else {
                val pool = trues.ifEmpty { allIds }
                val b = pool.sample(rng, min(3, pool.size)).toMutableList()
                if (falses.isNotEmpty() && rng.nextDouble() < 0.5) b.add(falses.random(rng))
                b.distinct()
            }
            aiPlayers.add(
                AiPlayer(
                    id = "P${i + 1}", name = names[i], slot = slots[i],
                    persona = com.rulebook.game.ai.Prompts.SURVIVOR_PERSONAS[slots[i]] ?: "幸存者",
                    isAnomaly = isAno, beliefs = bel.toMutableList(),
                    suspicion = (0 until 5).filter { it != i }
                        .associate { "P${it + 1}" to rng.nextInt(3).toDouble() }.toMutableMap(),
                )
            )
        }

        log("system", "【$title】\n${base.background}")
        // v2.2.1 角色支线：为每个异常者生成执笔人密令（异步，生成前用默认密令）
        val directiveMap = mutableMapOf<String, String>()
        for (p in aiPlayers.filter { it.isAnomaly }) {
            directiveMap[p.id] = "悄悄伪装成担忧大家的好人，适度误导规则理解，把嫌疑引向清醒者。"
        }
        if (director.slots()[com.rulebook.game.ai.Scriptwriter.SLOT]?.provider != "mock") {
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                for (p in aiPlayers.filter { it.isAnomaly }) {
                    try {
                        val d = com.rulebook.game.ai.Scriptwriter.gmDirectiveFor(
                            director.slots(), p.name, p.persona.split("。")[0], seed)
                        if (d != null) directiveMap[p.id] = d
                    } catch (_: Throwable) {}
                }
            }
        }
        directivesByPlayer.clear(); directivesByPlayer.putAll(directiveMap)

        // v2.3：狼人杀审判模式——不设探索期，开局即入夜审判（身份推理为核心玩法）
        if (gameMode == "judge") {
            log("rule", "【玩法 · 狼人杀审判】今晚没有探索的时间——第一夜就到了。规则真假只能从彼此的言行里猜，" +
                "每夜你必须从在场者中指认一个『它』。多言多败，沉默也可能死。")
        } else if (gameMode == "duel") {
            log("rule", "【玩法 · 当面对抗】『它』不满足于躲在规则后面——每夜审判前，它会随机挑一人与玩家当面对决：" +
                "剪刀石头布 / 摇骰比大小 / 翻牌比大小。胜者得线索，败者失理智。敢不敢应战，是你的选择。")
        }

        // v2.2：世界书构建（场景/房间/规则/密档条目）
        val _lore = com.rulebook.game.memory.Lorebook.build(
            base.name, base.background, rooms.map { Triple(it.id, it.name, it.desc) },
            rules, escapeHint, aiPlayers.filter { it.isAnomaly }.map { it.name })
        (lorebook as MutableList).clear(); (lorebook as MutableList).addAll(_lore)

        log("rule", "【主线：活下去。】墙上的守则共有 ${rules.size} 条（其中混有被人篡改或凭空多出来的假规则）。" +
            "你们之中混进了 $nAnomaly 个「它」。活过 $maxTurns 夜迎来黎明，或在夜间审判中放逐全部异常。" +
            "在「探索」中验证规则真伪，在「讨论/投票」中找出异常。你的言行会影响大家对你的判断。" +
            "——而写规则的那个「它」有一个致命的习惯：它总会留一道门缝。找到它，你就能逃出去。")

// 剧本来源播报
        if (scriptSource != null) log("system", "（本局剧本由 ${scriptSource} 动态生成，路线完全随机。）")
        // v2.0.4：可解性保证——至少 2 条真规则，并从真规则中指派 1 条为本局逃生漏洞（执笔人的笔缝）
        val trueCount = rules.count { it.isTrue }
        if (trueCount < 2) {
            val unknowns = rules.filter { !it.isTrue }
            for (r in unknowns.take(2 - trueCount)) {
                val i = rules.indexOfFirst { it.id == r.id }
                rules[i] = rules[i].copy(isTrue = true)
            }
        }
        val trueIds = rules.filter { it.isTrue }.map { it.id }
        if (trueIds.isNotEmpty()) {
            val eid = trueIds[rng.nextInt(trueIds.size)]
            val ei = rules.indexOfFirst { it.id == eid }
            rules[ei] = rules[ei].copy(tags = rules[ei].tags + "escape")
            escapeRuleId = eid
        }

        log("narration", listOf(
            "头顶的灯管轻轻嗡鸣了一声，墙上的守则纸角无风自动。",
            "远处传来一声很轻的关门声。你数了数在场的人，好像哪里不对。",
            "空气里浮起铁锈味，有人在低声念着墙上的某一条规则。",
        ).random(rng))
    }

    private fun <T> List<T>.sample(rng: Random, n: Int): List<T> =
        this.toMutableList().also { it.shuffle(rng) }.take(n)

    private fun log(kind: String, text: String, speaker: String? = null, modelTag: String? = null, reveal: Boolean = false) {
        logs.add(
            LogEntry(
                id = logs.size + 1, turn = turn, phase = phase, kind = kind, text = text,
                speaker = speaker, modelTag = modelTag,
                time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()), reveal = reveal,
            )
        )
    }

    fun roomName(rid: String): String = rooms.firstOrNull { it.id == rid }?.name ?: rid

    private fun aliveAis(): List<AiPlayer> = aiPlayers.filter { it.alive }

    private fun context(): SpeakContext {
        val recent = logs.takeLast(18).map { "[${it.kind}] ${if (it.speaker != null) it.speaker + ":" else ""}${it.text.take(120)}" }
        val lastPe = logs.lastOrNull { it.kind == "event" }?.text ?: ""
        return SpeakContext(
            beat = beat, turn = turn, seed = seed, recentLogs = recent,
            suspects = aliveAis().filter { it.marked }.map { it.name },
            lastPlayerEvent = lastPe,
            directives = directivesByPlayer.toMap(), // v2.2.1：异常者 GM 密令
        )
    }

    private fun appendAiSpeeches(speeches: Map<String, String>) {
        for (p in aiPlayers) {
            val t = speeches[p.id] ?: continue
            val healthy = director.slotStatus[p.slot]?.healthy ?: false
            val modelTag = if (healthy) cfg[p.slot]?.model ?: "-" else "离线人格"
            log("chat", t, speaker = p.name, modelTag = modelTag)
        }
    }

    private fun checkDeath(): Boolean {
        if (san <= 0 && result == null) {
            san = 0
            finish(false, "你成为了规则的一部分",
                "你最后听见的是自己的声音在替那条规则念出下一句。第二天，人们在新贴的守则末尾发现了一行熟悉的笔迹——那是你留给后来者的忠告。")
            return true
        }
        return false
    }

    private fun finish(win: Boolean, t: String, text: String) {
        phase = "ended"
        busy = false
        result = GameResult(
            win = win, title = t, text = text,
            truths = rules.map { Triple(it.num, it.text, it.isTrue) },
            anomalies = aiPlayers.filter { it.isAnomaly }.map { it.name },
            escapeHint = escapeHint, scriptSource = scriptSource,
        )
        log("system", "【结局·$t】$text")
    }

    /** 主入口（对应 game.py handle） */
    suspend fun handle(act: Action): PublicState {
        if (busy) throw GameException("AI 正在思考或事件结算中，请稍候（前端会短暂禁用按钮）")
        if (phase == "ended" && act.type != "restart") throw GameException("本局已结束，可开启新的怪谈副本")
        try {
            busy = true
            when (act.type) {
                "move" -> { busy = false; move(act.room) }
                "explore" -> { busy = false; explore() }
                "choose" -> choose(act.option)
                "search" -> { busy = false; search() }
                "use_item" -> { busy = false; useItem(act.item ?: "") }
                "speak" -> speak((act.text ?: "").trim())
                "free" -> freeActCommit(act.text ?: "")
                "duel_pick" -> { duelPick(act.option ?: "rps", act.text ?: "rock") }
                "end_explore" -> endExplore()
                "vote" -> vote(act.target ?: "skip")
                else -> { busy = false; throw GameException("未知操作: ${act.type}") }
            }
        } finally {
            busy = false
            busyLabel = ""
        }
        return toPublic()
    }

    // ---------- 探索阶段动作 ----------
    private fun move(room: String?) {
        if (phase != "explore") return
        val rid = room ?: return
        if (rooms.any { it.id == rid }) {
            currentRoom = rid
            val rdesc = rooms.first { it.id == rid }.desc
            log("story", "你来到【${roomName(rid)}】。$rdesc")
        }
    }

    private suspend fun explore() {
        if (phase != "explore" || pendingEvent != null) return
        if (gameMode == "judge") { // v2.3：狼人杀模式无探索，直接入夜审判
            endExplore()
            return
        }
        if (narrativeMode) { // v2.1：叙事模式——GM 局面 + 自动收集 AI 自由行动
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                try {
                    val people = aliveAis().joinToString("、") { "${it.name}${if (it.isAnomaly) "（异）" else ""}" }
                    val verified = rules.filter { it.publicStatus == RuleStatus.TRUE || it.publicStatus == RuleStatus.FALSE }
                        .joinToString("；") { "第${it.num}条已${if (it.publicStatus == RuleStatus.TRUE) "证真" else "证伪"}" }
                    val loreHits = com.rulebook.game.memory.Lorebook.collect(lorebook, roomName(currentRoom) + " " + logs.takeLast(6).joinToString(" ") { it.text.take(40) }, godView, 6)
                    val sceneFrame = (loreHits + listOf(scenario.tagline)).joinToString("\n")
                    // v2.2.4：向量记忆召回——历史日志中与当前情境最相关的 3 条事件
                    val idx = logs.filter { it.kind in listOf("event", "story", "vote") }.map { it.id to it.text }
                    val recalled = com.rulebook.game.memory.VectorRecall.recall(idx, currentSceneText, 3)
                        .ifEmpty { logs.takeLast(5).map { "[最近] ${it.text.take(50)}" } }
                    // v2.3.8 PR-2：三跳管线封装为 Director.narrativeBeat（PhaseHandler 蓝图第 2 步）
                    val beat = director.narrativeBeat(
                        sceneFrame, roomName(currentRoom), people, aliveAis(), rules, verified,
                        recalled, memoryOf = { p -> p.memory.takeLast(4).joinToString("；") },
                        inventory = inventory, roomsForParse = rooms.map { it.name })
                    currentSceneText = beat.scene
                    log("event", "【局面】$currentSceneText")
                    // AI 意图即刻登记（move 类只记录叙事，不挪动全局房间——全局位置由玩家决策者决定）
                    for ((pid, intent, action) in beat.aiEntries) {
                        freeActions.add(pid to intent)
                    }
                    for ((pid, intent, action) in beat.aiEntries) {
                        if (pid == "me") continue
                        when {
                            action.startsWith("speak:") -> log("chat", action.removePrefix("speak:"), speaker = nameOf(pid))
                            else -> log("story", "${nameOf(pid)}决定：$intent")
                        }
                    }
                } catch (_: Throwable) {}
            }
            return
        }
        if ((roomExplores[ExploreKey(turn, currentRoom)] ?: 0) >= 2) {
            log("story", "【${roomName(currentRoom)}】这一夜能查的地方都查过了，再去其他房间看看吧，或者结束探索进入夜间审判。")
            return
        }
        roomExplores[ExploreKey(turn, currentRoom)] = (roomExplores[ExploreKey(turn, currentRoom)] ?: 0) + 1
        val events = RulesEngine.buildEventsForRoom(currentRoom, roomName(currentRoom), rules, rng)
        val fresh = events.filter { e -> e.ruleId == null || !usedRuleEvents.contains(e.ruleId) }
        val ev = fresh.randomOrNull(rng) ?: events.random(rng)
        pendingEvent = ev
        log("story", "【遭遇 · ${ev.title}】\n${ev.desc}")
    }

    private suspend fun choose(optionId: String?) {
        if (phase != "explore") return
        val ev = pendingEvent ?: return
        val rule = rules.firstOrNull { it.id == ev.ruleId }
        val opt = ev.options.firstOrNull { it.id == optionId } ?: ev.options[0]
        val res = RulesEngine.resolveOption(rule, opt.id, rng)
        san = min(maxSan, san + res.sanDelta)
        if (res.reveal != null && rule != null) rule.publicStatus = res.reveal
        if (res.hintTrue != null && rule != null) rule.hintTrue = res.hintTrue
        if (res.gotClue) {
            clues += 1
            if (rng.nextDouble() < 0.4 && scenario.items.isNotEmpty()) {
                val it = scenario.items.random(rng)
                if (!inventory.contains(it)) inventory.add(it)
            }
        }
        if (opt.id == "defy" && rule != null && rule.isTrue) {
            // 当众违背真规则，会引来正常 AI 的怀疑
            for (p in aliveAis()) p.suspicion["me"] = (p.suspicion["me"] ?: 0.0) + 1.0
        }
        if (rule != null) usedRuleEvents.add(rule.id)
        pendingEvent = null
        // v2.0.6：写入各角色记忆流——他们亲眼看见玩家的选择
        for (p in aliveAis()) {
            p.memory.add("[第${turn}夜·目击] 玩家在${roomName(currentRoom)}选择了：${opt.label.take(24)}")
            if (p.memory.size > 12) p.memory.removeAt(0)
        }
        log("event", "你的选择：${opt.label}\n${res.text}")
        beat += 1
        busyLabel = "幸存者正在议论你的举动…"
        // 抽 2~3 名存活 AI 对玩家刚才的行为即时反应
        val pool = aliveAis().toMutableList().also { it.shuffle(rng) }.take(min(3, aliveAis().size))
        val speeches = director.speakBatch(pool, rules, context().copy(lastPlayerEvent = res.text))
        appendAiSpeeches(speeches)
        checkDeath()
    }

    private fun search() {
        if (phase != "explore" || searched[currentRoom] == turn) return
        searched[currentRoom] = turn
        val lines = mutableListOf<String>()
        val unknown = rules.filter { it.publicStatus == RuleStatus.UNKNOWN }
        if (unknown.isNotEmpty() && rng.nextDouble() < 0.65) {
            val r = unknown.random(rng)
            r.publicStatus = if (r.isTrue) RuleStatus.TRUE else RuleStatus.FALSE
            clues += 1
            lines.add("你找到一份被撕掉一半的交接记录，上面清楚佐证了第 ${r.num} 条是【${if (r.isTrue) "真规则" else "假规则"}】！")
        } else {
            val alive = aliveAis()
            if (alive.isNotEmpty()) {
                val t = alive.random(rng)
                val truthful = rng.nextDouble() < 0.65
                val looksSus = (t.isAnomaly && truthful) || (!t.isAnomaly && !truthful)
                if (looksSus) {
                    lines.add("你用房间的金属小镜照了照众人离开的方向——镜子里一闪而过的倒影让【${t.name}】显得很不对劲（污染读数异常，仅供参考）。")
                    for (p in alive) if (p.id != t.id) p.suspicion[t.id] = (p.suspicion[t.id] ?: 0.0) + 1.5
                } else {
                    lines.add("温度计量下来，【${t.name}】刚才坐过的位置体温余温是正常的——TA 大概率是活人。")
                }
            }
        }
        if (rng.nextDouble() < 0.45 && scenario.items.isNotEmpty()) {
            val pool = scenario.items.filter { !inventory.contains(it) }
            if (pool.isNotEmpty()) {
                val item = pool.random(rng)
                inventory.add(item)
                lines.add("搜到道具【$item】，已放入随身物品。")
            }
        }
        // v2.0.6：搜查结果写入目击者记忆
        aliveAis().forEach { p ->
            p.memory.add("[第${turn}夜·听说] 玩家刚搜查了${roomName(currentRoom)}")
            if (p.memory.size > 12) p.memory.removeAt(0)
        }
        if (lines.isEmpty()) {
            lines.add("你只找到了一些潮湿的纸屑，纸屑上用指甲划着：'别全信墙上的字。'（SAN -2）")
            san -= 2
        }
        log("event", lines.joinToString("\n"))
        checkDeath()
    }

    private fun useItem(itemName: String) {
        if (!inventory.contains(itemName)) return
        inventory.remove(itemName)
        when (listOf("heal", "verify", "cleanse").random(rng)) {
            "heal" -> {
                san = min(maxSan, san + 16)
                log("event", "你使用了【$itemName】稳住心神。远处的杂音似乎远了一些。（SAN +16）")
            }
            "verify" -> {
                val unk = rules.filter { it.publicStatus == RuleStatus.UNKNOWN }
                if (unk.isNotEmpty()) {
                    val r = unk.random(rng)
                    r.publicStatus = if (r.isTrue) RuleStatus.TRUE else RuleStatus.FALSE
                    log("event", "你借助【$itemName】映出了字迹被涂改的痕迹——第 ${r.num} 条被确认为【${if (r.isTrue) "真规则" else "假规则"}】！")
                } else {
                    san = min(maxSan, san + 12)
                    log("event", "所有规则已有定论，【$itemName】化作了让你安心的微光。（SAN +12）")
                }
            }
            else -> {
                san = min(maxSan, san + 8)
                log("event", "【$itemName】在你掌心发烫，替你挡下一次阴冷的窥视。（SAN +8）")
            }
        }
    }

    private suspend fun speak(text: String) {
        if (text.isEmpty()) return
        if (phase != "explore" && phase != "judge") return
        log("chat", text.take(300), speaker = "你（玩家）", modelTag = "human")
        busyLabel = "幸存者们正在回应你…"
        var pool = aliveAis().toMutableList()
        if (phase == "explore") {
            pool.shuffle(rng)
            pool = pool.toMutableList().apply { if (size > 3) subList(3, size).clear() }
        }
        // 玩家质疑异常会影响 AI 对玩家的怀疑
        for (p in pool) {
            if (p.isAnomaly && ("你不是人" in text || "你是异常" in text || (p.name in text && "投" in text))) {
                p.suspicion["me"] = (p.suspicion["me"] ?: 0.0) + 0.5
            }
        }
        val speeches = director.speakBatch(pool, rules, context().copy(playerSpeech = text.take(200)))
        appendAiSpeeches(speeches)
        beat += 1
    }

    /** v2.1：登记一个自由行动（观战决策者）；全员到齐后 GM 结算 */
    private suspend fun registerFree(actor: String, text: String) {
        freeActions.removeAll { it.first == actor }
        freeActions.add(actor to text)
        if (currentSceneText.isEmpty()) currentSceneText = "空气骤然沉了下来——有什么东西正在注视着你们。"
        // v2.1.1：玩家决策者的行动即收束本轮（AI 行动已在局面生成时并行记录），避免 mock 下计数永不满足而卡死
        if (actor == "me" || freeActions.size >= aliveAis().size + 1) {
            // 跳3：GM 结算
            val resolved = director.gmResolve(currentSceneText, freeActions.map { nameOf(it.first) to it.second })
            if (resolved != null) {
                val (narration, deltas, revealNum) = resolved
                for ((pid, delta) in deltas) {
                    val target = if (pid == "me") null else aiPlayers.firstOrNull { it.id == pid }
                    if (target != null && !target.alive) continue
                    val clamped = delta.coerceIn(-12, 10)
                    if (pid == "me") {
                        san = (san + clamped).coerceAtLeast(0)
                    } else if (clamped < -6) {
                        // AI 受重创仅表现为状态恶化（引擎不杀死 AI——由审判决定生死）
                        aiPlayers.firstOrNull { it.id == pid }?.status = "状态恶化"
                    }
                }
                revealNum?.toIntOrNull()?.let { n ->
                    rules.firstOrNull { it.num == n }?.let { r ->
                        r.publicStatus = if (r.isTrue) RuleStatus.TRUE else RuleStatus.FALSE
                    }
                }
                log("event", "【结算】$narration")
            } else {
                // GM 不可用：经典兜底结算
                log("event", "【结算】众人各自行动了一轮，夜色更深了。（执笔人暂离，引擎代笔）")
                san -= 2
            }
            freeActions.clear()
            beat += 1
            // v2.1.1：叙事轮消耗探索次数（否则 can.explore 永真，永远进不了夜间审判）
            roomExplores[ExploreKey(turn, currentRoom)] = (roomExplores[ExploreKey(turn, currentRoom)] ?: 0) + 1
            checkDeath()
        }
    }

    private fun duelKindLabel(kind: String): String = when (kind) {
        "rps" -> "剪刀石头布"; "dice" -> "摇骰比大小"; else -> "翻牌比大小"
    }

    /** v2.3：当面对抗结算（玩家出招 → AI 应招 → 定胜负 → 引擎记账） */
    private fun duelPick(kind: String, playerPick: String) {
        val active = activeDuel ?: return
        val oppId = active.opponentId
        val opp = aiPlayers.firstOrNull { it.id == oppId } ?: return
        val aiPick = when (kind) {
            "rps" -> listOf("rock", "paper", "scissors")[rng.nextInt(3)]
            "dice" -> (1 + rng.nextInt(6)).toString()
            else -> (1 + rng.nextInt(13)).toString() // card
        }
        val win: Boolean = when (kind) {
            "rps" -> (playerPick == "rock" && aiPick == "scissors") ||
                (playerPick == "scissors" && aiPick == "paper") ||
                (playerPick == "paper" && aiPick == "rock")
            "dice" -> (playerPick.toIntOrNull() ?: 0) > (aiPick.toIntOrNull() ?: 0)
            else -> (playerPick.toIntOrNull() ?: 0) > (aiPick.toIntOrNull() ?: 0)
        }
        val draw = playerPick == aiPick
        if (draw) {
            san = (san + 2).coerceAtMost(maxSan)
            log("event", "【对决·${duelKindLabel(kind)}】你与${opp.name}打成了平手，双方各怀鬼胎地退开。（SAN +2）")
        } else if (win) {
            san = (san + 8).coerceAtMost(maxSan)
            clues += 1
            log("event", "【对决·${duelKindLabel(kind)}】你出${playerPick}，${opp.name}出$aiPick——你赢了！${opp.name}不服气地别过脸。（SAN +8，线索 +1）")
            for (p in aliveAis()) if (p.id != oppId) p.suspicion[oppId] = (p.suspicion[oppId] ?: 0.0) + 1.0
        } else {
            san -= 8
            log("event", "【对决·${duelKindLabel(kind)}】你出${playerPick}，${opp.name}出$aiPick——你输了，一阵冷意钻进后颈。（SAN -8）")
        }
        activeDuel = null
        duel = null
        checkDeath()
    }

    private suspend fun freeActCommit(text: String) {
        registerFree("me", text.take(60))
    }

    // ---------- 夜间结算 + 审判阶段 ----------
    private suspend fun endExplore() {
        if (phase != "explore" || pendingEvent != null) return
        busyLabel = "夜幕降临，异常正在行动…"
        // 1) AI 夜间私下行动简报（确定性引擎模拟）
        val briefs = mutableListOf<String>()
        for (p in aliveAis()) {
            val rm = rooms.random(rng)
            if (p.isAnomaly) {
                if (rng.nextDouble() < 0.45) {
                    val dmg = 4 + rng.nextInt(5)
                    san -= dmg
                    briefs.add("后半夜，你听见有人贴着门缝念第 ${rules.random(rng).num} 条，声音像极了【${p.name}】的嗓音，醒来时后颈全是冷汗。（SAN -$dmg）")
                } else {
                    briefs.add("守夜人瞥见【${p.name}】独自去了【${rm.name}】，脚步很轻，回来时鞋底沾着暗红色的灰。")
                }
            } else {
                briefs.add("【${p.name}】夜里摸去了【${rm.name}】，天亮前带回一句嘟囔：「那边有地方的规矩跟咱们听到的不一样。」")
            }
        }
        // v2.0.6：夜行观察写入各自记忆
        for ((i, p) in aliveAis().withIndex()) {
            if (i < briefs.size) {
                p.memory.add("[第${turn}夜·亲历] " + briefs[i].take(44))
                if (p.memory.size > 12) p.memory.removeAt(0)
            }
        }
        for (b in briefs) log("story", b)
        // v2.2：L1 夜纪要 + L2 战况摘要（执笔人可用时由模型产出，离线用要点拼接）
        nightMemory.addNight(turn, briefs.take(3).joinToString("；") { it.take(40) })
        val alive = aliveAis().map { it.name }.joinToString("、")
        nightMemory.updateGlobal("第$turn 夜后存活：$alive；SAN=$san；已验证真规则 ${rules.count { it.publicStatus == RuleStatus.TRUE }} 条")
        for (b in briefs) log("story", b) // 原有播报保留
        // v2.2.5：反思机制——每 3 夜全员对记忆做一次反思（Generative Agents）
        if (turn % 3 == 0) {
            try {
                for (p in aliveAis()) {
                    val insight = director.reflect(p, rules, context())
                    p.memory.add(0, "[反思·第$turn 夜] $insight")
                    if (p.memory.size > 12) p.memory.removeAt(p.memory.size - 1)
                }
                log("narration", "夜深了，每个人都在心里重新盘算着什么……（第 $turn 夜的反思时刻）")
            } catch (_: Throwable) {}
        }
        // v2.0.5：执笔人每夜干预——「它」用专属模型亲述今晚的暗处动作（失败静默落模板）
        try {
            val gmLine = director.gmNightNarrate(briefs, turn)
            if (gmLine != null) log("narration", gmLine, speaker = "执笔人", modelTag = "scriptwriter")
        } catch (_: Throwable) {}
        // v2.0.7：执笔人动态污染——每夜最多暗中改写一条"未验证"规则（全场不超过 2 次）。
        // 改写是概率性的、不透露具体条目：已验证的规则不会被改（保护玩家的探索成果与可解性）。
        if (gmRewrites < 2 && rng.nextDouble() < 0.75) {
            // 优先把"已验证为真"的保命规则翻转为假（规则怪谈最深的恐惧：你以为验证过的，它偷偷改了）；
            // 逃生漏洞规则绝不改（可解性保证）；已验证为假的与未验证的为次选。
            val verified = rules.filter { it.publicStatus == RuleStatus.TRUE && it.id != escapeRuleId }
            val candidates = verified.ifEmpty { rules.filter { it.id != escapeRuleId } }
            if (candidates.isNotEmpty()) {
                val victim = candidates.random(rng)
                val vi = rules.indexOfFirst { it.id == victim.id }
                val flipped = rules[vi].copy(isTrue = !rules[vi].isTrue, publicStatus = RuleStatus.UNKNOWN)
                rules[vi] = flipped
                gmRewrites += 1
                log("narration", "灯灭了十秒。再亮起时，墙上守则的字迹重排了一瞬——有一条规定在你们眼皮底下被『它』悄悄改写了。你们此前对它的任何验证，都作废了。（去重新验证。）")
            }
        }
        beat += 1
        busyLabel = "审判开始，幸存者们各执一词…"
        // 2) 全体存活 AI 审判讨论
        appendAiSpeeches(director.speakBatch(aliveAis(), rules, context()))
        // 3) 主持人播报
        val summary = briefs.take(2).joinToString("；") { it.take(36) }
        val fallback = listOf(
            "第 $turn 夜还没过完。广播里响起沙沙的电流声：『活到现在的人，未必都是人。请在天亮前投出你们怀疑的名字。』",
            "走廊尽头的钟敲了十三下。今晚有人验证了一条活路，也有人把命押在了假规则上。该投票了。",
            "夜风从门缝里灌进来。墙上的某条守则字迹似乎又淡了一点——留给你们犹豫的时间不多了。",
        ).random(rng)
        val nar = director.narrate("本夜事件摘要：$summary。当前进入规则审判投票阶段，请播报。", fallback)
        log("narration", nar, speaker = "夜间广播", modelTag = "host")
        phase = "judge"
        votes.clear()
        voteReasons.clear()
        // v2.3：当面对抗模式——审判前『它』随机挑一名幸存者与玩家对决
        if (gameMode == "duel") {
            val alive = aliveAis()
            if (alive.isNotEmpty()) {
                val opp = alive.random(rng)
                val created = ActiveDuel(opp.id, opp.name, listOf("rps", "dice", "card")[rng.nextInt(3)])
                activeDuel = created
                duel = DuelView(created.opponentId, created.opponentName, created.kind, canPick = true)
                log("event", "【当面对抗】『它』把${created.opponentName}推到你面前：${duelKindLabel(created.kind)}。应战（胜：SAN+8/线索+1，负：SAN-8）。")
            }
        }
        checkDeath()
    }

    private suspend fun vote(targetIn: String) {
        if (phase != "judge") return
        val aliveIds = aliveAis().map { it.id }
        val target = if (targetIn in aliveIds || targetIn == "skip") targetIn else "skip"
        votes["player_done"] = "true"
        votes["player"] = target
        val tname = aiPlayers.firstOrNull { it.id == target }?.name ?: "跳过投票（不指认任何人）"
        log("vote", "你投给了：$tname", speaker = "投票")

        busyLabel = "其他幸存者正在投票…"
        // AI 投票：异常或深度怀疑玩家的 AI 可能投玩家
        val candOpts = aiPlayers.filter { it.alive }.map { Triple(it.id, it.name, it.isAnomaly) } +
            Triple("me", "你（玩家）", false)
        val tasks = aliveAis().map { p ->
            val susMe = p.suspicion["me"] ?: 0.0
            if ((p.isAnomaly && rng.nextDouble() < 0.28) || (susMe >= 3 && rng.nextDouble() < 0.6)) {
                "me" to listOf(
                    "刚才那个试探反应太奇怪了，我怀疑你被污染了。",
                    "大家都在守规矩，只有他一直在赌，我觉得不对劲。",
                    "对不起，但我真觉得他从刚才起就不太像正常人了。",
                ).random(rng)
            } else {
                director.vote(p, candOpts, rules, context())
            }
        }
        val results = tasks // 已按顺序返回（协程内部并行）
        val counts = mutableMapOf<String, MutableList<String>>()
        aliveAis().forEachIndexed { i, p ->
            val (tid, reason) = results[i]
            votes[p.id] = tid
            voteReasons[p.id] = reason
            counts.getOrPut(tid) { mutableListOf() }.add(p.name)
            log("vote", "投给【${nameOf(tid)}】 —— “$reason”", speaker = p.name)
        }
        counts.getOrPut(target) { mutableListOf() }.add("你")

        // 计算被放逐者（唯一最高票才放逐）
        val ranked = counts.entries.sortedByDescending { it.value.size }
        val topN = ranked.firstOrNull()?.value?.size ?: 0
        val leaders = ranked.filter { it.value.size == topN }.map { it.key }
        val summaryLines = ranked.filter { it.key != "skip" }
            .map { "${nameOf(it.key)} 得 ${it.value.size} 票（${it.value.joinToString("、")}）" }
            .ifEmpty { listOf("今晚众人选择了沉默，没有人被投票出局。") }

        if (leaders.size == 1 && leaders[0] != "skip") {
            val outId = leaders[0]
            if (outId == "me") {
                log("vote", summaryLines.joinToString("\n") + "\n\n平票之外的最高票指向了你。他们害怕地把你推进了黑暗的里间，锁上了门……")
                finish(false, "多数人的善意",
                    "你成了今夜被公投出来的「异常」。门外有人哭着道歉，也有人长舒一口气。而在真正漆黑的走廊尽头，某个东西笑出了声。")
                return
            }
            val out = aiPlayers.first { it.id == outId }
            out.alive = false
            // v2.0.6：放逐写入全体记忆（下一轮发言会引用）
            aliveAis().forEach { p ->
                p.memory.add("[第${turn}夜·审判] ${out.name} 被我们投了出去")
                if (p.memory.size > 12) p.memory.removeAt(0)
            }
            log("vote", summaryLines.joinToString("\n"))
            if (out.isAnomaly) {
                out.status = "已净化"
                out.revealedRole = "anomaly"
                log("event", "【审判结果】${out.name} 被留在亮着灯的房间里。午夜钟声响起时，TA 的影子开始像墨一样化开——【${out.name} 就是「它」伪装的异常！】成功净化一个污染源。", reveal = true)
                beat += 1
                val fb = "${out.name}的身体在黑雾里散成灰，但剩下的呼吸声里，也许还混着别的东西。"
                val nar = director.narrate("被投票出局的是${out.name}，经审判确认它正是异常，已被净化。请播报。", fb)
                log("narration", nar, speaker = "夜间广播", modelTag = "host")
                if (aiPlayers.filter { it.isAnomaly }.all { !it.alive }) {
                    san = min(maxSan, san + 10)
                    finish(true, "黎明之前，雾散了",
                        "最后一个异常在你眼前崩解。第一缕真正的晨光穿过窗户照在守则上，那些假规则的字迹一条条褪去。你活下来了，并且亲手把真相从谎言里剔了出来。")
                    return
                }
            } else {
                out.status = "被放逐（无辜）"
                out.revealedRole = "human"
                san -= 12
                val unk = rules.filter { it.publicStatus == RuleStatus.UNKNOWN }
                var relic = ""
                if (unk.isNotEmpty()) {
                    val r = unk.random(rng)
                    r.publicStatus = if (r.isTrue) RuleStatus.TRUE else RuleStatus.FALSE
                    val tw = if (r.isTrue) "真的" else "假的"
                    relic = "被拖走前，TA 死死攥着你的袖子喊出最后一句话：『第 ${r.num} 条……我亲眼看过的，第 ${r.num} 条是$tw！』"
                }
                log("event", "【审判结果】${out.name} 被众人放逐。黑雾散去后，地上只留着 TA 的一只鞋——TA 只是个普通人！$relic（误杀无辜，SAN -12）")
                if (checkDeath()) return
            }
        } else {
            log("vote", summaryLines.joinToString("\n") + "\n\n【审判结果】出现了平票或全员弃票。灯忽然全灭了十秒，再亮起时，桌上的守则少了一角——谁也说不清算不算好事。")
            san -= 4
            if (checkDeath()) return
        }

        // 下一夜或黎明结算
        if (turn >= maxTurns) {
            // v2.0.4：若玩家已在探索中验证出逃生漏洞规则（公开确认为真）→ 触发"抓漏洞逃出"结局
            val escapeRule = escapeRuleId?.let { rules.firstOrNull { r -> r.id == it } }
            if (escapeRule != null && escapeRule.publicStatus == RuleStatus.TRUE) {
                finish(true, "从执笔人的笔缝里逃了出去",
                    "你抓住了那份守则里唯一的一线生机——第 ${escapeRule.num} 条。它本想用规则写死所有人，却不得不在规则里留下一道门缝。你从门缝里挤了出去。" +
                        (escapeHint?.let { "\n\n【执笔人的漏洞设计揭晓】$it" } ?: ""))
                return
            }
            val aliveAno = aiPlayers.filter { it.isAnomaly && it.alive }.map { it.name }
            if (aliveAno.isNotEmpty()) {
                finish(true, "惨胜：把怪物留在昨夜",
                    "天亮了，出口终于出现。你活了下来，但回头望去，${aliveAno.joinToString("、")}站在人群里对你笑了笑——TA 跟着你一起走出了那扇门。（你撑到了黎明，但未能揪出全部异常，也始终没有找到它留在规则里的那道门缝）")
            } else {
                finish(true, "真正的黎明", "阳光照进走廊，所有影子都在正确的位置。你靠自己的判断活到了天亮，也拆穿了这里的谎言。")
            }
            return
        }
        turn += 1
        phase = "explore"
        votes.clear()
        voteReasons.clear()
        usedRuleEvents.clear()
        pendingEvent = null
        san = min(maxSan, san + 6)
        log("rule", "第 $turn 夜开始了。昨晚死掉的人没有回来，墙上的字却好像又多了一行……（进入新一夜，SAN 略回升 +6；可继续探索验证规则）")
    }

    private fun nameOf(tid: String): String = when (tid) {
        "skip" -> "跳过投票"
        "me", "player" -> "你（玩家）"
        else -> aiPlayers.firstOrNull { it.id == tid }?.name ?: tid
    }

    // ---------- 状态快照（供 Compose UI 消费） ----------
    /** v2.0.8：剧本战报导出——终局后可一键分享（执笔人剧本 + 真相 + 漏洞揭晓 + 结局） */
    fun exportScript(): String {
        val res = result
        val r = res
        val sb = StringBuilder()
        sb.append("《诡夜守则》战报 · $title\n")
        sb.append("剧本来源：${scriptSource ?: "内置场景"}（执笔人随机生成）\n")
        sb.append("结局：【${r?.title ?: "进行中"}】${r?.text?.take(120) ?: ""}\n")
        sb.append("\n—— 本局规则真相 ——\n")
        rules.forEach { sb.append("第${it.num}条 ${if (it.isTrue) "【真】" else "【假】"} ${it.text}\n") }
        escapeHint?.let { sb.append("\n—— 执笔人的漏洞设计揭晓 ——\n$it\n") }
        sb.append("\n「它」是：${aiPlayers.filter { it.isAnomaly }.joinToString("、") { it.name }}\n")
        sb.append("—— 由 Android 原生版《诡夜守则》AI 全自动生成与游玩 ——")
        return sb.toString()
    }

    fun toPublic(): PublicState {
        val ais = aiPlayers.map { p ->
            val sc = cfg[p.slot] ?: SlotConfig()
            val st = director.slotStatus[p.slot]
            // v2.0.7：贝叶斯嫌疑均值——其他存活 AI 对此人的怀疑平均分
            val susAvg = if (aiPlayers.size <= 1) 0.0 else
                aiPlayers.filter { it.id != p.id }.map { it.suspicion[p.id] ?: 0.0 }
                    .let { l -> if (l.isEmpty()) 0.0 else l.sum() / l.size }
            AiCardView(
                id = p.id, name = p.name, slot = p.slot, alive = p.alive,
                status = p.status, revealedRole = p.revealedRole,
                model = sc.model.ifEmpty { "-" }, provider = sc.provider,
                health = when {
                    sc.provider == "mock" -> "离线人格"
                    st?.healthy == false -> "离线人格兜底"
                    else -> "真实模型就绪/待命"
                },
                personaShort = p.persona.split("。")[0],
                suspicionAvg = (susAvg * 10).let { kotlin.math.round(it) } / 10.0,
            )
        }
        val can = mutableMapOf(
            "move" to false, "explore" to false, "choose" to false, "search" to false,
            "speak" to (phase == "explore" || phase == "judge"),
            "end_explore" to false, "vote" to false, "use_item" to inventory.isNotEmpty(),
        )
        val curExplored = roomExplores[ExploreKey(turn, currentRoom)] ?: 0
        if (phase == "explore" && !busy) {
            can["move"] = true
            can["explore"] = pendingEvent == null && curExplored < 2
            can["choose"] = pendingEvent != null
            can["search"] = searched[currentRoom] != turn && pendingEvent == null
            can["end_explore"] = pendingEvent == null
        } else if (phase == "judge" && !busy) {
            can["vote"] = !votes.containsKey("player_done")
            can["duel_pick"] = activeDuel != null
        }
        val roomViews = rooms.map { r ->
            r.copy(
                searchedThisTurn = searched[r.id] == turn,
                exploredThisTurn = (roomExplores[ExploreKey(turn, r.id)] ?: 0) >= 1,
                exploreFull = (roomExplores[ExploreKey(turn, r.id)] ?: 0) >= 2,
            )
        }
        return PublicState(
            id = id, title = title, scenarioName = scenario.name, tagline = scenario.tagline,
            turn = turn, maxTurns = maxTurns, phase = phase, busy = busy, busyLabel = busyLabel,
            san = san, maxSan = maxSan, clues = clues,
            inventory = inventory.toList(), currentRoom = currentRoom,
            currentRoomName = roomName(currentRoom),
            rooms = roomViews, rules = rules.toList(), aiPlayers = ais,
            pendingEvent = pendingEvent,
            votes = votes.toMap(), voteReasons = voteReasons.toMap(),
            logs = logs.takeLast(160), can = can, result = result,
            nAnomalyTotal = aiPlayers.count { it.isAnomaly },
            nAnomalyAlive = aiPlayers.count { it.isAnomaly && it.alive },
            modelSummary = ais.map { it.model }.distinct().sorted().joinToString(", "),
            godView = godView,
            anomalyIds = if (godView) aiPlayers.filter { it.isAnomaly }.map { it.id } else emptyList(),
            duel = duel,
            gameMode = gameMode,
        )
    }
}

private fun <T> List<T>.random(rng: Random): T = this[rng.nextInt(size)]
private fun <T> List<T>.randomOrNull(rng: Random): T? = if (isEmpty()) null else this[rng.nextInt(size)]
