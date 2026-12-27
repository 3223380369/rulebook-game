package com.rulebook.game.memory

/** v2.3.3：分层记忆（L0 原始日志由引擎持有；此处管理 L1 每夜纪要与 L2 战况摘要）。
 *  依据研究 docs/v2.2_memory_context_research.md（分层记忆 L0→L1→L2）。（原 MemorySystem.kt 拆分） */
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
