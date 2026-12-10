package io.github.mangi.eta.agent.model

/**
 * 上下文用量元信息与「收尾拦截」判据的纯函数集合。
 *
 * 抽出独立对象有两个目的：
 *  1. 可测——这些判据是 fork 补全「模型拿不到真实用量只能猜」「承诺了要继续却收工」两个缺口的核心，
 *     必须能单测，而它们原本散落在 AgentLoop 私有方法里无法直接触达；
 *  2. 不破坏 AgentLoop / AgentContextSession 的封装——调用方只做委托。
 *
 * 缓存安全约定：gaugeText 的产物会被追加进 tool_result 末尾、一次性写入 messages 且之后不再改动。
 * 前缀稳定对 DeepSeek/OpenAI 前缀匹配与 Anthropic cache_control 断点前移均安全，
 * 因为「已发送内容不变」是所有前缀缓存的共同前提。不要把 gaugeText 改成每轮变化的 system 片段。
 */
internal object AgentCompletionGauge {
    /** 判定「承诺要继续/列出下一步，却没有实际动作」的收尾标记。 */
    val CLOSING_MARKERS = listOf(
        "下一步", "接下来", "然后继续", "我继续", "接着", "要不要继续", "是否继续",
        "剩余", "还剩", "我会继续", "下一轮",
    )

    /** 判定用户要求「一直跑到完成」的指令标记。 */
    val COMPLETION_MARKERS = listOf(
        "一直执行", "一直做", "持续执行", "持续做", "全部做完", "做完", "做到完",
        "直到完成", "直到做完", "不要停", "别停", "连续做", "连续执行",
        "全程执行", "一口气", "跑到底", "全部完成",
    )

    /**
     * 用量元信息文本。used 或 window 未知、窗口非法时返回 null——
     * 宁可不注入，也不向模型注入臆测数据（这正是要修的缺口）。
     */
    fun gaugeText(used: Int?, window: Int?): String? {
        if (used == null || used < 0) return null
        if (window == null || window <= 0) return null
        val percent = ((used * 100L) / window).toInt().coerceIn(0, 100)
        val band = when {
            percent < 60 -> "充裕"
            percent < 80 -> "偏多"
            else -> "紧张"
        }
        val usedK = used / 1_000
        val windowK = window / 1_000
        return "[Eta] 当前上下文 ${percent}%（${usedK}K/${windowK}K），$band。" +
            "这是精确值，据此决策；不要因推测的余量不足而缩短工作。"
    }

    /** 判定这轮是「承诺要继续、却没有实际动作」的收尾。 */
    fun isClosingWithoutAction(content: String): Boolean {
        if (content.isBlank()) return false
        return CLOSING_MARKERS.any { content.contains(it) }
    }

    /** 判定用户消息是否明确要求「一直跑到完成」。 */
    fun isCompletionDirective(text: String): Boolean {
        if (text.isBlank()) return false
        return COMPLETION_MARKERS.any { text.contains(it) }
    }
}
