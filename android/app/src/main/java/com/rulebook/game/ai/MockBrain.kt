package com.rulebook.game.ai

import com.rulebook.game.engine.AiPlayer
import com.rulebook.game.engine.Rule
import java.util.Random

/** 离线人格大脑：没有本地大模型时保证游戏完整可玩（完整迁移自 app/ai/mock_brain.py） */
object MockBrain {

    private fun ruleById(rules: List<Rule>, id: String?): Rule? =
        rules.firstOrNull { it.id == id }

    fun speak(p: AiPlayer, rules: List<Rule>, beat: Int, seed: Long, suspects: List<String>, lastPlayerEvent: String): String {
        val rng = Random("$seed-$beat-${p.id}".hashCode().toLong())
        val past: List<String> = p.pastSpeeches
        fun fresh(candidates: List<String>): String =
            candidates.filter { c -> past.none { it == c || it.contains(c.take(20)) } }
                .ifEmpty { candidates }.pick(rng)
        val isAno = p.isAnomaly
        val belRules = rules.filter { p.beliefs.contains(it.id) }
        val rulePick = belRules.pickOrNull(rng) ?: rules.pickOrNull(rng)

        if (isAno) {
            // 异常倾向于把假规则说成真理，或把脏水泼向表现清醒的人
            val falseRules = rules.filter { !it.isTrue }
            val rUse = if (falseRules.isNotEmpty() && rng.nextDouble() < 0.65) falseRules.pick(rng) else rulePick
            val lines = mutableListOf<String>()
            if (rUse != null) {
                if (rUse.isTrue) {
                    lines.addAll(listOf(
                        "我劝你们别乱来，${rUse.num}号守则千万别碰，我刚才就觉得周围不对劲。",
                        "第${rUse.num}条你们先记着，谁要是不当回事，别怪我没提醒。",
                    ))
                    if (rng.nextDouble() < 0.45) {
                        lines.clear()
                        lines.addAll(listOf(
                            "依我看第${rUse.num}条被人动过手脚，真出事的时候死板遵守才是害死大家。",
                            "都什么时候了还抱着第${rUse.num}条不放？要我说，关键时刻得反着来才能活。",
                        ))
                    }
                } else {
                    lines.addAll(listOf(
                        "这条我敢打包票：第${rUse.num}条「${rUse.text.take(24)}」准没错，大家都照这个做！",
                        "你们犹豫什么？${rUse.text.take(20)}——这明明是保命规矩，不听我的后果自负。",
                    ))
                }
            } else {
                lines.add("今晚太邪门了，大家先别分散，谁说的都先打个问号。")
            }
            if (rng.nextDouble() < 0.35 && suspects.isNotEmpty()) {
                lines.add("倒是${suspects.pick(rng)}，刚才的反应你们不觉得太冷静了吗？")
            }
            return if (rng.nextDouble() < 0.7) lines.take(3).pick(rng) else lines.joinToString(" ")
        }

        // 正常幸存者：依据自己相信的规则集表态，或回应玩家遭遇
        val opening = when (p.slot) {
            "survivor_1" -> listOf("都先停一下，别扎堆。", "我刚检查了周围，气味不对。", "听着，我先说结论：")
            "survivor_2" -> listOf("梳理一下逻辑。", "信息还不够，但有个矛盾点。", "从概率上讲：")
            "survivor_3" -> listOf("我干了三十年保安，", "咳，都听老头子一句：", "邪乎，真邪乎……")
            "survivor_4" -> listOf("老话讲，事出反常必有妖……", "这个讲究，像旧时候的规矩。", "民俗里有说法：")
            else -> listOf("我的妈呀，", "先说好我可不想死这儿，", "哥几个姐几个，")
        }.pick(rng)

        val body = mutableListOf<String>()
        if (lastPlayerEvent.isNotEmpty() && rng.nextDouble() < 0.45) {
            val ref = com.rulebook.game.engine.RulesEngine.extractRuleRef(lastPlayerEvent)
            if ("假规则" in lastPlayerEvent || "代价" in lastPlayerEvent || "SAN -1" in lastPlayerEvent) {
                body.add((if (ref != null) "你刚才那一下我看着都瘆得慌，$ref……" else "你刚才那一下我看着都瘆得慌……") +
                    "这事儿记死了，别再有人犯同样的错。")
            } else if ("真规则" in lastPlayerEvent) {
                body.add("你刚才这步走得稳！" + (ref ?: "这条规矩") + "看来真能保命，回头大家互相提个醒。")
            }
        }
        if (rulePick != null) {
            val trust = if (rng.nextDouble() < 0.75) rulePick.isTrue else !rulePick.isTrue
            if (trust) {
                body.add("我个人是认第${rulePick.num}条的——「${rulePick.text.take(22)}」，宁可信其有。")
            } else {
                body.add("第${rulePick.num}条我看着别扭，「${rulePick.text.take(20)}」这话太顺耳了，像故意写给我们看的。")
            }
        }
        body.add(listOf(
            "投票的时候都想想清楚再举手。",
            "等会儿真投错了，今晚就更难熬了。",
            "谁刚才去了偏僻房间的，自己心里最好有点数。",
            "先别内讧，但也不能一点防备都没有。",
        ).pick(rng))

        return (opening + body.joinToString("")).take(120)
    }

    /** 返回 (targetId, reason)。每个角色独立随机种子，避免同回合投票完全一致。 */
    fun mockVote(p: AiPlayer, candidates: List<Pair<String, String>>, seed: Long, turn: Int): Pair<String, String> {
        // candidates: List<id to name>，附 isAnomalySecret 需另行传入；这里用带秘密的三元组重载
        throw NotImplementedError("use mockVote with secrets")
    }

    fun mockVote(
        p: AiPlayer,
        candidates: List<Triple<String, String, Boolean>>, // id, name, isAnomalySecret
        suspicion: Map<String, Double>,
        seed: Long,
        turn: Int,
    ): Pair<String, String> {
        val rng = Random("vote-$seed-$turn-${p.id}-${p.slot}".hashCode().toLong())
        val alive = candidates.filter { it.first != p.id }
        if (alive.isEmpty()) return "skip" to "没人可投"
        if (p.isAnomaly) {
            // 异常优先投给正常的、看起来清醒的人
            val nonAno = alive.filter { !it.third }
            val pool = nonAno.ifEmpty { alive }
            val target = pool.pick(rng)
            return target.first to "这人今晚到处试探规则，我觉得他最不干净。"
        }
        // 正常 AI 投给公开嫌疑最高者（嫌疑 + 随机扰动）
        val scored = alive.sortedByDescending { (suspicion[it.first] ?: 0.0) + rng.nextDouble() * 2 }
        val top = scored.first()
        if ((suspicion[top.first] ?: 0.0) <= 1 && rng.nextDouble() < 0.45) {
            return "skip" to "现在证据还不够，我想再看看，别误伤好人。"
        }
        val reasons = listOf(
            "${top.second}刚才对规则的改动和反应太反常了。",
            "好几件事凑在一起看，${top.second}最解释不通。",
            "我宁可先投${top.second}试试，总比留着隐患强。",
        )
        return top.first to reasons.pick(rng)
    }
}

private fun <T> List<T>.pick(rng: Random): T = this[rng.nextInt(size)]
private fun <T> List<T>.pickOrNull(rng: Random): T? = if (isEmpty()) null else this[rng.nextInt(size)]
