package com.rulebook.game.ai

import com.rulebook.game.engine.Rule

/** v2.2：世界书（Lorebook）+ 分层记忆 + 上下文预算器
 *  依据研究 docs/v2.2_memory_context_research.md（SillyTavern 关键词触发/递归扫描、
 *  分层记忆 L0→L1→L2、Anthropic 上下文工程）。
 *  引擎是唯一事实源；本系统只决定"哪些事实进入本次 prompt"。 */
object MemorySystem {

    data class Entry(val keys: List<String>, val content: String, val godOnly: Boolean = false)

    /** 从剧本构造世界书条目（执笔人剧本与内置场景通用） */
    fun build(
        sceneName: String, background: String, rooms: List<Triple<String, String, String>>,
        rules: List<Rule>, escapeHint: String?, anomalies: List<String>,
    ): List<Entry> {
        val entries = mutableListOf<Entry>()
        entries.add(Entry(listOf(sceneName, "场景", "背景"), "【场景】$sceneName：$background"))
        rooms.forEach { (_, name, desc) ->
            entries.add(Entry(listOf(name, "房间"), "【地点】$name：$desc"))
        }
        rules.forEach { r ->
            val status = when (r.publicStatus) {
                com.rulebook.game.engine.RuleStatus.TRUE -> "已证真"
                com.rulebook.game.engine.RuleStatus.FALSE -> "已证伪"
                else -> "未验证"
            }
            // 规则条目 godOnly=false 但内容只含公开信息；真伪全知由上帝视角另加
            entries.add(Entry(listOf("第${r.num}条", "规则${r.num}", r.text.take(8)),
                "【守则第${r.num}条】${r.text}（公开状态：$status）"))
        }
        anomalies.forEach { a ->
            entries.add(Entry(listOf(a, "异常", "它"), "【GM 密档】$a 是本局异常之一。", godOnly = true))
        }
        escapeHint?.let { entries.add(Entry(listOf("漏洞", "逃生", "门缝"), "【GM 密档】逃生漏洞设计：$it", godOnly = true)) }
        return entries
    }

    /** 关键词触发收集（含一轮递归：命中的条目内容再触发其他条目） */
    fun collect(entries: List<Entry>, contextText: String, godView: Boolean, maxEntries: Int = 8): List<String> {
        val picked = LinkedHashSet<Entry>()
        val haystack = contextText
        for (e in entries) {
            if (e.godOnly && !godView) continue
            if (e.keys.any { k -> k.isNotBlank() && haystack.contains(k) }) picked.add(e)
        }
        // 一轮递归扫描
        val combined = picked.joinToString(" ") { it.content }
        for (e in entries) {
            if (e in picked) continue
            if (e.godOnly && !godView) continue
            if (e.keys.any { k -> k.isNotBlank() && combined.contains(k) }) picked.add(e)
            if (picked.size >= maxEntries) break
        }
        return picked.take(maxEntries).map { it.content }
    }
}

/** v2.2：分层记忆（L0 原始日志由引擎持有；此处管理 L1 每夜纪要与 L2 战况摘要） */
class NightMemory {
    private val l1 = mutableListOf<Pair<Int, String>>()   // 夜 -> 纪要
    @Volatile var l2: String = ""                          // 全局战况摘要
        private set

    fun addNight(turn: Int, summary: String) {
        l1.removeAll { it.first == turn }
        l1.add(turn to summary.take(120))
        while (l1.size > 8) l1.removeAt(0)
    }

    fun updateGlobal(text: String) { l2 = text.take(150) }

    /** 按预算组装记忆段（L2 常驻 → 相关 L1 → 其余 L1 按夜倒序） */
    fun assemble(maxChars: Int): String {
        val sb = StringBuilder()
        if (l2.isNotEmpty()) sb.append("【战况】").append(l2).append('\n')
        for ((turn, s) in l1.asReversed()) {
            val piece = "【第${turn}夜纪要】$s\n"
            if (sb.length + piece.length > maxChars) break
            sb.append(piece)
        }
        return sb.toString().trim()
    }

    fun size(): Int = l1.size
}

/** v2.2.4：轻量向量记忆召回——字符 bigram 余弦相似度（零依赖，纯 Kotlin） */
object VectorRecall {
    fun bigrams(text: String): Map<String, Int> {
        val t = text.filter { !it.isWhitespace() }
        val m = mutableMapOf<String, Int>()
        for (i in 0 until t.length - 1) m[t.substring(i, i + 2)] = (m[t.substring(i, i + 2)] ?: 0) + 1
        return m
    }

    fun similarity(a: String, b: String): Double {
        val ma = bigrams(a); val mb = bigrams(b)
        if (ma.isEmpty() || mb.isEmpty()) return 0.0
        var dot = 0
        for ((k, v) in ma) dot += v * (mb[k] ?: 0)
        var na = 0; var nb = 0
        for (v in ma.values) na += v * v
        for (v in mb.values) nb += v * v
        val denom = Math.sqrt(na.toDouble()) * Math.sqrt(nb.toDouble())
        return if (denom == 0.0) 0.0 else dot / denom
    }

    /** 召回与 query 最相关的 topK 条历史（index: (id, text)），无关项(相似度<0.15)过滤 */
    fun recall(index: List<Pair<Int, String>>, query: String, topK: Int = 3): List<String> {
        return index.map { (id, text) -> Triple(id, text, similarity(query, text)) }
            .filter { it.third > 0.15 }
            .sortedByDescending { it.third }
            .take(topK)
            .map { "[历史] ${it.second.take(80)}" }
    }
}
