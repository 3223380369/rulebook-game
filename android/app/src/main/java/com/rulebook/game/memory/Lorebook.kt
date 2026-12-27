package com.rulebook.game.memory

import com.rulebook.game.engine.Rule

/** v2.3.3：世界书（Lorebook）——关键词触发注入 + 一轮递归扫描。
 *  依据研究 docs/v2.2_memory_context_research.md（SillyTavern 世界书机制）。
 *  引擎是唯一事实源；本对象只决定"哪些事实进入本次 prompt"。（原 MemorySystem.kt 拆分） */
object Lorebook {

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
