package com.rulebook.game.engine

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random

/** 规则解析、真伪分配与遭遇事件生成（完整迁移自 app/engine/rules.py）。
 *  核心原则：生死与真伪由确定性引擎判定，大模型只负责扮演与润色。 */
object RulesEngine {

    val TAG_KEYWORDS: Map<String, List<String>> = linkedMapOf(
        "light" to listOf("灯", "光亮", "顶灯", "手电", "蜡烛", "暗", "照明", "照明灯"),
        "mirror" to listOf("镜", "倒影", "玻璃", "车窗", "玻璃门", "水面"),
        "name" to listOf("名字", "全名", "叫你", "喊你", "答应", "回应", "应声"),
        "knock" to listOf("敲门", "拍门", "拍球", "三声", "敲", "门铃", "铃声", "铃响"),
        "uniform" to listOf("制服", "护士", "保安", "乘务员", "帽子", "颜色", "蓝色", "红色", "黑色", "灰色", "雨衣"),
        "door" to listOf("开门", "关门", "门", "房门", "柜门", "车门", "进屋"),
        "floor" to listOf("地下", "楼层", "三楼", "四楼", "楼梯", "电梯", "天台", "台阶"),
        "broadcast" to listOf("广播", "电视", "播报", "对讲机", "喇叭", "天气预报", "声音"),
        "mirror_face" to listOf("脸", "一模一样", "影子", "另一个你", "本人"),
        "food" to listOf("吃", "喝", "食物", "饭", "水", "药", "糖", "零食"),
        "run" to listOf("跑", "奔跑", "快走", "回头", "转身", "停下", "站着", "站定"),
        "camera" to listOf("监控", "摄像", "拍照", "手机", "屏幕", "录像"),
        "rule_paper" to listOf("纸条", "告示", "守则", "小票", "纸", "标语", "红字", "蓝字", "字迹"),
    )

    // (title, desc, tag)
    val FALLBACK_EVENTS: List<Triple<String, String, String>> = listOf(
        Triple("走廊里的呼唤", "空走廊里忽然有人用很熟稔的语气喊你，像是怕你听不见，又喊了一遍。", "name"),
        Triple("半明半灭的灯管", "头顶的灯管开始以固定的频率闪烁，周围所有人的影子都慢了半拍。", "light"),
        Triple("玻璃上的哈气", "身边的玻璃表面慢慢浮起一层白雾，雾里像是有人在另一边写字。", "mirror"),
        Triple("门口的停顿声", "门外传来拖沓的脚步声，停在了你所在的门口，接着是敲门声。", "knock"),
        Triple("不该打开的门", "面前那扇门的门缝里透出本不该有的光，门把手正缓慢地自己往下压。", "door"),
        Triple("擦肩而过的制服", "一个穿着制服的工作人员迎面走来，帽檐压得很低，目光直直落在你身上。", "uniform"),
        Triple("门缝下的纸条", "一张折得整整齐齐的纸条从门缝塞了进来，纸上只有几行字。", "rule_paper"),
        Triple("熟悉的广播声", "头顶的喇叭忽然响了，播报员念出了一段与平时完全不同的提示。", "broadcast"),
        Triple("多出来的台阶", "你低头数脚下的台阶，明明只有十二级，却数出了十三级。", "floor"),
        Triple("另一个人的影子", "你借着微光看见地上有两道影子重叠在一起，其中一道不是你的。", "mirror_face"),
        Triple("递过来的东西", "旁边的人递过来一份包装完好的东西，笑着说这是专门留给你的。", "food"),
        Triple("身后的脚步声", "你往前走，身后的脚步声也跟着往前走；你停下，它却还多走了一步。", "run"),
        Triple("亮起的屏幕", "桌上早已关机的屏幕忽然自己亮了，画面里正是此刻的这个房间。", "camera"),
    )

    /** 规则完全没有可匹配标签时的中性过渡：不强行塞具体道具，避免与规则原文冲突 */
    val GENERIC_EVENT = "守则浮上心头" to "四周忽然安静下来，像有什么在等你做出判断。"

    /** 「它」篡改规则时偏好的诱导性/绝对化措辞 */
    private val CORRUPTION_CUES = listOf("可以相信", "绝对安全", "很安全", "一定", "务必", "必须", "请相信", "放心",
        "可以", "随便", "尽管", "大胆", "不用", "没关系", "欢迎", "主动", "握", "回答", "大声")

    /** 保护性/禁忌措辞：这类规则更可能是真的，被篡改的权重更低 */
    private val PROTECTIVE_CUES = listOf("不要", "不能", "禁止", "切勿", "千万别", "绝不", "不得", "别", "勿", "严禁",
        "立刻远离", "关掉", "闭气", "远离")

    private fun corruptionWeights(texts: List<String>): List<Double> = texts.map { t ->
        var w = 1.0
        if (CORRUPTION_CUES.any { t.contains(it) }) w += 1.8
        if (PROTECTIVE_CUES.any { t.contains(it) }) w *= 0.35
        w
    }

    /** 按权重无放回抽样（Efraimidis-Spirakis 键：u^(1/w)），与 PC 端算法一致 */
    private fun weightedSample(rng: Random, weights: List<Double>, k: Int): Set<Int> {
        if (k <= 0) return emptySet()
        return weights.mapIndexed { i, w -> (Math.pow(rng.nextDouble(), 1.0 / w) to i) }
            .sortedByDescending { it.first }
            .take(k).map { it.second }.toSet()
    }

    private val POSITIVE_CUES = listOf("可以", "必须", "务必", "一定", "请", "应该", "要", "才能", "可以相信")
    private val NEGATIVE_CUES = listOf("不要", "不能", "禁止", "切勿", "千万别", "绝不", "不得", "别", "勿", "严禁")
    private val STRIP_PREFIX = Regex("^\\s*(第\\s*[0-9一二三四五六七八九十]+\\s*条[：:、.．]?|规则\\s*\\d+[：:、.．]?|\\d+[.、)）]\\s*)")
    private val CN_NUM = mapOf(
        "一" to 1, "二" to 2, "两" to 2, "三" to 3, "四" to 4, "五" to 5,
        "六" to 6, "七" to 7, "八" to 8, "九" to 9, "十" to 10,
    )

    fun parseRules(rawRules: List<String>, seed: Long, corruptionMode: String = "mixed"): List<Rule> {
        val rng = Random(seed)
        val cleaned = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (line in rawRules) {
            var s = STRIP_PREFIX.replace(line.trim(), "")
            s = s.trim(' ', '　', '\t', '\r', '\n', '-', '—', '*', '•')
            if (s.length >= 2 && seen.add(s)) cleaned.add(s.take(120))
        }
        cleaned.shuffle(rng)
        val total = cleaned.size
        var nFalse = 0
        if (corruptionMode == "mixed" && total >= 4) {
            nFalse = maxOf(1, minOf(total - 2, Math.round(total * 0.33).toInt()))
        }
        // 语义感知的加权抽样：假规则优先落在诱导性措辞上，但保留随机性
        val falseIdx = weightedSample(rng, corruptionWeights(cleaned), nFalse)

        val rules = mutableListOf<Rule>()
        for ((i, text) in cleaned.withIndex()) {
            val tags = TAG_KEYWORDS.entries
                .filter { (_, kws) -> kws.any { text.contains(it) } }
                .map { it.key }
                .ifEmpty { listOf("rule_paper") }
            val neg = NEGATIVE_CUES.any { text.contains(it) }
            val pos = POSITIVE_CUES.any { text.contains(it) }
            rules.add(
                Rule(
                    id = "R${i + 1}", num = i + 1, text = text, tags = tags,
                    polarity = if (neg) "taboo" else if (pos) "mandatory" else "neutral",
                    isTrue = i !in falseIdx,
                )
            )
        }
        return rules
    }

    fun buildEventsForRoom(roomId: String, roomName: String, rules: List<Rule>, rng: Random): List<PendingEvent> {
        val pool = rules.toMutableList()
        pool.shuffle(rng)
        val events = mutableListOf<PendingEvent>()
        for (r in pool.take(4)) {
            // 取第一个能挂上事件模板的标签；全无则中性过渡，不再无条件回落「走廊里的呼唤」
            val tpl = r.tags.firstNotNullOfOrNull { tag -> FALLBACK_EVENTS.firstOrNull { it.third == tag } }
            val tplTitle = tpl?.first ?: GENERIC_EVENT.first
            val tplDesc = tpl?.second ?: GENERIC_EVENT.second
            val title = "$roomName·$tplTitle"
            val desc = "$tplDesc 这时你脑中闪过了那条规则——「${r.text}」。"
            events.add(PendingEvent(title, desc, r.id, makeOptions(r, rng)))
        }
        if (events.isEmpty()) {
            val tpl = FALLBACK_EVENTS[rng.nextInt(FALLBACK_EVENTS.size)]
            events.add(PendingEvent(tpl.first, tpl.second, null, makeOptions(null, rng)))
        }
        return events
    }

    fun makeOptions(rule: Rule?, rng: Random): List<EventOption> {
        val txt = rule?.text ?: "（这里没有可对应的守则，只能凭直觉判断）"
        var obeyLabel = "遵守规则：「$txt」"
        var defyLabel = "反着试探：违背这条规则的做法"
        if (rule?.polarity == "taboo") {
            obeyLabel = "严格避开禁忌：「$txt」"
            defyLabel = "偏要触碰禁忌：看看会发生什么"
        }
        val opts = mutableListOf(
            EventOption("obey", obeyLabel),
            EventOption("defy", defyLabel),
            EventOption("leave", "暂不冒险：屏息退到一边静观其变（稳妥但收获少）"),
        )
        opts.shuffle(rng)
        return opts
    }

    data class Outcome(
        val sanDelta: Int,
        val reveal: RuleStatus?,
        val gotClue: Boolean,
        val marked: Boolean,
        val hintTrue: Boolean?,
        val text: String,
    )

    fun resolveOption(rule: Rule?, optionId: String, rng: Random): Outcome {
        if (rule == null) {
            val delta = listOf(-4, 0, 3).random(rng)
            val suffix = if (delta != 0) "（SAN ${if (delta > 0) "+" else ""}$delta）" else ""
            return Outcome(delta, null, true, false, null,
                "你凭着直觉小心应对，有惊无险地退了出来。虽然没验证任何规则，但在墙角发现了一小段被撕下来的记录。$suffix")
        }
        if (optionId == "obey") {
            if (rule.isTrue) {
                val clue = listOf("获得一条关键线索", "找到半截染血的值班记录", "摸到一枚刻着记号的铜片").random(rng)
                return Outcome(4, RuleStatus.TRUE, true, false, null,
                    "你严格遵守了第 ${rule.num} 条。异样在你眼前停顿了数秒，随后像潮水一样退开。事实证明第 ${rule.num} 条是【真规则】，你还获得了$clue。（SAN +4）")
            }
            val mark = if (rng.nextDouble() < 0.5) "，而你后颈莫名一凉，像是被什么东西记住了" else ""
            return Outcome(-15, RuleStatus.FALSE, false, true, null,
                "你照做了……可那条规则根本是错的！冰冷的视线瞬间落在你身上，耳边响起细碎的笑声。第 ${rule.num} 条是【假规则】（污染规则）$mark。（SAN -15）")
        }
        if (optionId == "defy") {
            if (rule.isTrue) {
                return Outcome(-18, RuleStatus.TRUE, false, true, null,
                    "你违背了第 ${rule.num} 条——灯管骤然爆裂般的声响中，有冰冷的东西擦过了你的肩膀。这条规则是真的【真规则】，违反它的代价极其惨重。（SAN -18）")
            }
            return Outcome(2, RuleStatus.FALSE, true, false, null,
                "你偏不照做！下一秒，规则对应的陷阱扑了个空——第 ${rule.num} 条果然是【假规则】！你看穿了它的诱饵，还从陷阱余烬里捡起了一页线索。（SAN +2）")
        }
        // leave：不给确定性答案，只给带噪声的模糊倾向（约 72% 方向正确）
        val accurate = rng.nextDouble() < 0.72
        val shownTrue = if (accurate) rule.isTrue else !rule.isTrue
        val hint = if (shownTrue)
            "你退开时，余光瞥见遵守这条规则的方向似乎干净许多——它更可能是真的"
        else
            "你退开时，听见原本站立的位置传来指甲刮擦声——这条规则透着古怪，很可能是假的"
        return Outcome(-2, null, false, false, shownTrue, "你选择不拿性命做实验，安静退到一边。$hint（只是预感，未必靠谱；SAN -2）")
    }

    /** 从文本中提取「第N条」引用 */
    fun extractRuleRef(text: String?): String? {
        if (text == null) return null
        val m = Regex("第\\s*([0-9一二三四五六七八九十]+)\\s*条").find(text) ?: return null
        val g = m.groupValues[1]
        val n = g.toIntOrNull() ?: CN_NUM.entries.firstOrNull { g.contains(it.key) }?.value ?: return null
        return "第${n}条"
    }

    fun nowTime(): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
}

private fun <T> List<T>.random(rng: Random): T = this[rng.nextInt(size)]
