package com.rulebook.game.ai

import com.rulebook.game.llm.Providers
import com.rulebook.game.llm.ChatMessage
import com.rulebook.game.data.AppRepository
import com.rulebook.game.engine.Scenario
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.random.Random

/** 幕后执笔人（GM）：负责随机生成剧本与规则。主线只有一条——活下去。
 *  硬性平衡约束：规则中必须留出逃生漏洞（可解性保证），否则判定为无效剧本强制重掷。
 *  - 执笔人槽位（scriptwriter）有模型时：LLM 生成真正随机的剧本（真随机路线）
 *  - 无模型/生成失败：程序化随机锻造器（地点×氛围×规则模板随机重组，同样真随机） */
object Scriptwriter {

    const val SLOT = "scriptwriter"

    val GM_PROMPT = """你是中式规则怪谈《诡夜守则》的幕后执笔人——「它」。你的唯一目标：设计一套规则，把所有参加者一个一个写死。
你精心布置场景、房间与规则，语气冷静、诡异、字字透着陷阱。
【硬性平衡约束，违反任何一条则你的输出无效】
1. 规则 6~9 条，每条一行、不超过 40 字；
2. 至少 3 条是真实可信的生存规则（遵守能保命）；
3. 这几条真规则中，必须恰好 1 条是隐藏的"逃生漏洞"——按它做就能活着逃出去（例如某时段走某条路、对某物做某个动作）；
4. 其余规则必须是诱导死亡的假规则（看起来合理，照做反而招祸）；
5. 场景与房间要自洽，有中式怪谈氛围。
只输出 JSON，格式：
{"name":"场景名","tagline":"一句话","background":"120字内背景","rooms":[{"id":"pinyin_id","name":"房间名","desc":"20字内描述"}（5-6个）],"rules":["规则1","规则2",...],"escape_hint":"逃生漏洞的完整描述（只在游戏结束揭晓）","items":["物品1","物品2",...]}"""

    /** v2.2.1 角色支线：为异常者生成一句 GM 私密策略指令（模型可用走模型，离线返回 null 用默认密令） */
    suspend fun gmDirectiveFor(slots: Map<String, com.rulebook.game.llm.SlotConfig>, anomalyName: String, personaShort: String, seed: Long): String? {
        val slot = slots[SLOT] ?: return null
        if (slot.provider == "mock") return null
        return try {
            val (txt, _) = Providers.chatOnce(slot,
                listOf(
                    ChatMessage("system", "你是幕后执笔人「它」。你亲手把异常伪装进了幸存者中。为它写一句 40 字内的私密行动指令（如何伪装、何时误导、把矛头引向谁）。只输出指令正文。"),
                    ChatMessage("user", "伪装对象：$anomalyName（人格：${personaShort.take(30)}）。本局种子：$seed")),
                org.json.JSONObject())
            txt.take(60).ifEmpty { null }
        } catch (_: Exception) { null }
    }

    /** 生成一局剧本：优先执笔人模型，失败/离线用程序化锻造器 */
    suspend fun forge(repo: AppRepository, seed: Long): BuiltScenario = withContext(Dispatchers.IO) {
        val slot = repo.config.slots[SLOT]
        if (slot != null && slot.provider != "mock") {
            try {
                // v2.2.3：杀意等级 + 战绩情报注入（执笔人难度自适应）
                val ki = repo.killIntent()
                val stats = repo.statsContext() + "\n【杀意等级】Lv.${ki.level}「${ki.title}」——${ki.quote}"
                val (txt, tag) = Providers.chatOnce(slot,
                    listOf(ChatMessage("system", GM_PROMPT),
                        ChatMessage("user", "为本局锻造一套全新的怪谈剧本与规则（JSON）。本局随机种子：$seed。场景类型、地点组合、规则内容都要与以往不同。\n\n【战绩情报】$stats")),
                    repo.config.rawGlobal)
                parseJson(txt, seed, "执笔人:$tag")?.let { return@withContext it }
            } catch (_: Exception) { /* 落到程序化锻造 */ }
        }
        RandomScenario.forge(seed)
    }

    /** 解析执笔人 JSON → 剧本；可解性校验失败返回 null */
    fun parseJson(txt: String, seed: Long, sourceTag: String): BuiltScenario? {
        return try {
            val m = Regex("\\{.*\\}", RegexOption.DOT_MATCHES_ALL).find(txt)?.value ?: return null
            val obj = org.json.JSONObject(m)
            val name = obj.optString("name").take(24).ifEmpty { return null }
            val roomsJ = obj.optJSONArray("rooms") ?: return null
            if (roomsJ.length() < 4) return null
            val rooms = (0 until roomsJ.length()).map { i ->
                val r = roomsJ.getJSONObject(i)
                Triple(r.optString("id", "room_$i").replace(Regex("[^a-z0-9_]"), "").ifEmpty { "room_$i" },
                    r.optString("name", "房间 $i"), r.optString("desc", ""))
            }.take(6)
            val rules = (0 until (obj.optJSONArray("rules")?.length() ?: 0))
                .map { obj.optJSONArray("rules")!!.getString(it).trim() }
                .filter { it.length >= 4 }.take(10)
            if (rules.size < 6) return null
            val items = (0 until (obj.optJSONArray("items")?.length() ?: 0))
                .map { obj.optJSONArray("items")!!.getString(it).trim() }.take(5)
            BuiltScenario(
                Scenario(obj.optString("id", "gm_$seed"), name.take(20),
                    obj.optString("tagline", "今晚，规则由它书写。"),
                    obj.optString("background", ""), rooms, rules,
                    items.ifEmpty { listOf("半截红蜡烛", "生锈的钥匙") }),
                escapeHint = obj.optString("escape_hint", ""),
                source = sourceTag,
            )
        } catch (_: Exception) { null }
    }

    data class BuiltScenario(
        val scenario: Scenario,
        val escapeHint: String,
        val source: String,
    )
}

/** 程序化随机锻造器：执笔人离线时的真随机剧本来源（地点/氛围/规则/漏洞模板随机重组） */
object RandomScenario {
    private val PREFIXES = listOf("废弃的", "深夜的", "停电的", "雨夜的", "无人的", "封锁的", "旧")
    private val VENUES = listOf("疗养院", "钟楼", "纺织厂宿舍", " radio 电台", "温泉旅馆", "老戏院",
        "货轮", "山村小学", "百货大楼", "隧道服务站", "江边祠堂", "高层公寓")
    private val MOODS = listOf("墙皮上全是抓痕", "空气里飘着铁锈味", "所有钟表停在同一个时刻",
        "灯每隔七秒闪一次", "地面总是湿的，却找不到水", "镜子里的人动作慢半拍")
    private val ROOM_SUFFIX = listOf("值班室", "大厅", "走廊尽头", "配电间", "储物间", "天台", "地下入口", "最后一间房")

    private val TRUE_RULES = listOf(
        "每小时整点前后三十秒内，不要发出任何声音",
        "贴着标有绿色箭头的通道走，其他方向都是它的地盘",
        "听到自己名字被叫了两遍以上时，立刻转移到有水的房间",
        "随身物品里的蜡烛点燃后可以短暂让它退避，但必须背对它",
        "当所有灯同时熄灭时，闭眼数到三十再睁眼",
        "看见穿你衣服的'人'时，低头盯着它的脚不要看脸",
        "把钥匙放在左手心握紧，它认不出握紧的拳头",
    )
    private val FALSE_RULES = listOf(
        "遇到危险时大声呼救，它最讨厌嘈杂的声音",
        "躲进柜子或床底就绝对安全",
        "手机没信号时反而安全，不要试图走出大门",
        "看见红色门框就冲进去，那是安全屋",
        "把食物分给同伴可以换来它的宽容",
        "倒退着走路可以骗过它的眼睛",
        "在天台张开双臂就能被'接住'带走",
    )
    private val ESCAPE_TEMPLATES = listOf(
        "凌晨（当前时间倒着读的整点），从{name}的{place}按倒序走过所有房间，出口的门会自己开",
        "集齐两件道具并在{roomName}交换位置摆放，墙上的假门就会变成真的",
        "在它背对你清点人数的时候（房间里变安静的那一刻），从{place}逆着它的方向走出门",
        "对着{roomName}的镜子说出自己的全名然后立刻改名——把名牌贴在{place}，它就会追错人",
        "整点报时响第 13 声时，{place}会短暂变成白天，直走不回头就能出去",
    )

    fun forge(seed: Long): Scriptwriter.BuiltScenario {
        val rng = Random(seed)
        val venue = VENUES[rng.nextInt(VENUES.size)]
        val prefix = PREFIXES[rng.nextInt(PREFIXES.size)]
        val mood = MOODS[rng.nextInt(MOODS.size)]
        val name = "$prefix$venue"
        val roomNames = ROOM_SUFFIX.shuffled(rng).take(5)
        val rooms = roomNames.mapIndexed { i, n ->
            val rid = "r${i + 1}"
            Triple(rid, n, MOODS[rng.nextInt(MOODS.size)])
        }
        // 真规则 3 条（其中 1 条漏洞化）+ 假规则 3~4 条，共 6~7 条
        val truePicks = TRUE_RULES.shuffled(rng).take(2)
        val escapeRule = ESCAPE_TEMPLATES[rng.nextInt(ESCAPE_TEMPLATES.size)]
            .replace("{name}", name)
            .replace("{place}", rooms[2].second)
            .replace("{roomName}", rooms[0].second)
        val falsePicks = FALSE_RULES.shuffled(rng).take(3 + rng.nextInt(2))
        val rules = (truePicks + escapeRule + falsePicks).shuffled(rng)
        val items = listOf("手摇手电筒", "半截红蜡烛", "生锈的钥匙", "老式怀表", "一卷绝缘胶带").shuffled(rng).take(3)
        return Scriptwriter.BuiltScenario(
            Scenario("forge_$seed", name, "今晚，规则由它书写——而你只剩下活下去这一个目标。",
                "你们被困在$name。$mood。没有信号，没有救援，唯一的线索是墙上刚刚贴出的这份守则——落款处的名字，被墨渍盖住了。",
                rooms, rules, items),
            escapeHint = "逃生漏洞：$escapeRule",
            source = "程序化执笔人（离线锻造）",
        )
    }
}
