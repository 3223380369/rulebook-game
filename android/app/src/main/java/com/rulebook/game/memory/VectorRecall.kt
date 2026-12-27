package com.rulebook.game.memory

/** v2.3.3：轻量向量记忆召回——字符 bigram 余弦相似度（零依赖，纯 Kotlin）。
 *  在 L0 历史日志中检索与当前情境最相关的事件注入 GM prompt。（原 MemorySystem.kt 拆分） */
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
