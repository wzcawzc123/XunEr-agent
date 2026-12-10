package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * L0 入口压缩：工具结果在**进入历史之前**做确定性瘦身（不调 LLM）。
 *
 * 设计依据（2026-11 上下文压缩 v3）：
 * - 「最便宜的 token 是根本没生成的 token」（Anthropic 工具结果清理的哲学）；
 * - 入口压缩发生在消息构造前，**不改写已有历史** → 对前缀缓存零影响；
 * - 纯字符串操作，确定性、零成本、可单元测试。
 *
 * 两条通道：
 * - **非结构化文本**（日志、命令原始输出）：超阈值保留头 + 尾，中间替换为省略标记（含行数），
 *   并顺带抽取错误/异常行，让模型一眼看到「哪里失败了」。全文仍在工具侧可重查。
 * - **结构化结果**（几乎所有工具的 JSON 信封）：绝不能按字符切——切在中间会让整份 JSON
 *   解析不回来，模型看到的是残缺结构（实测 `observe_screen` 的节点列表被砍到只剩头尾两段）。
 *   因此：低于 [STRUCTURED_LIMIT_CHARS] 原样返回（尊重各工具自己的 max_chars / max_bytes 上限，
 *   避免「调大 max_chars 反而拿得更少」）；超过时按字段/数组预算收缩，输出仍是合法 JSON，
 *   并把省略了什么写进 `_l0_compacted`，模型据此知道该分段重读还是换参数。
 */
internal object AgentToolOutputCompactor {

    /** 非结构化文本低于此长度原样返回，零开销。 */
    const val SOFT_LIMIT_CHARS = 12_000

    /**
     * 结构化（JSON）结果的放行阈值。
     *
     * 取值依据：各工具自身上限 + 信封开销。`fetch_url` text ≤16000 + links ≤8000；
     * `read_file` content ≤16000 字节；`terminal` stdout/stderr 各 ≤16000；
     * `observe_screen` 默认 60 节点 ≈ 14.6K、120 节点 ≈ 40K。低于这些上限却仍被 L0 砍，
     * 就是「省 token 的功能在费 token」。
     */
    const val STRUCTURED_LIMIT_CHARS = 32_000

    /** 结构化收缩后仍超过此长度，判定为病态超大（无字段/数组预算可压），退回文本压缩。 */
    private const val STRUCTURED_HARD_LIMIT_CHARS = 48_000

    const val KEEP_HEAD_CHARS = 1_600

    const val KEEP_TAIL_CHARS = 2_000

    /** 抽取的错误行最多保留几行、每行最多多长。 */
    private const val MAX_ERROR_LINES = 3
    private const val MAX_ERROR_LINE_CHARS = 240

    /** 记录省略信息的顶层键；模型与后续解析都能看到 L0 动过手。 */
    private const val COMPACTED_NOTE_KEY = "_l0_compacted"

    /** 结构化收缩的预算档位：第一档尽量少丢，第二档用于病态超大结果。 */
    private val STRUCTURED_BUDGETS = listOf(
        Budget(maxStringChars = 8_000, maxArrayItems = 40),
        Budget(maxStringChars = 2_000, maxArrayItems = 10),
    )

    private data class Budget(val maxStringChars: Int, val maxArrayItems: Int)

    private val ERROR_PATTERN = Regex(
        "(Exception|Error|FAILED|failed|Fatal|fatal|Caused by|错误|失败|异常|non-zero exit|exit code|E/AndroidRuntime|FATAL EXCEPTION)",
    )

    fun compact(content: String): String {
        if (content.length <= SOFT_LIMIT_CHARS) return content
        compactStructured(content)?.let { return it }
        return compactText(content)
    }

    /**
     * 结构化结果压缩；不是 JSON 对象或解析失败时返回 null，交给文本通道。
     *
     * 只处理顶层对象：工具结果一律是对象信封（`ok` / `code` / 载荷字段），
     * 顶层数组若也走结构化收缩就必须包一层对象才能标注省略项，那会改变形状，
     * 宁可退回文本通道保持既有行为。
     */
    private fun compactStructured(content: String): String? {
        if (!content.trimStart().startsWith("{")) return null
        val parsed = runCatching { JSONObject(content) }.getOrNull() ?: return null
        // 工具自己已经限过分页/条数，L0 不再二次削减。
        if (content.length <= STRUCTURED_LIMIT_CHARS) return content
        for (budget in STRUCTURED_BUDGETS) {
            val notes = mutableListOf<String>()
            val shrunk = shrinkObject(parsed, "$", budget, notes)
            val encoded = if (notes.isEmpty()) {
                shrunk.toString()
            } else {
                shrunk.put(COMPACTED_NOTE_KEY, JSONArray(notes)).toString()
            }
            if (encoded.length <= STRUCTURED_HARD_LIMIT_CHARS) return encoded
        }
        // 没有任何字段/数组超预算却仍然巨大（如上百个中等字段）：结构化收缩无能为力，
        // 退回文本压缩——宁可结构损坏，也不能让单条结果撑爆上下文。
        return null
    }

    private fun shrinkObject(
        source: JSONObject,
        path: String,
        budget: Budget,
        notes: MutableList<String>,
    ): JSONObject {
        val result = JSONObject()
        for (key in source.keys()) {
            val childPath = "$path.$key"
            when (val value = source.get(key)) {
                is String -> result.put(key, shrinkString(value, childPath, budget, notes))
                is JSONObject -> result.put(key, shrinkObject(value, childPath, budget, notes))
                is JSONArray -> result.put(key, shrinkArray(value, childPath, budget, notes))
                else -> result.put(key, value)
            }
        }
        return result
    }

    private fun shrinkArray(
        source: JSONArray,
        path: String,
        budget: Budget,
        notes: MutableList<String>,
    ): JSONArray {
        val result = JSONArray()
        val keep = minOf(source.length(), budget.maxArrayItems)
        for (index in 0 until keep) {
            val childPath = "$path[$index]"
            when (val value = source.get(index)) {
                is String -> result.put(shrinkString(value, childPath, budget, notes))
                is JSONObject -> result.put(shrinkObject(value, childPath, budget, notes))
                is JSONArray -> result.put(shrinkArray(value, childPath, budget, notes))
                else -> result.put(value)
            }
        }
        if (source.length() > keep) {
            notes += "$path 数组仅保留前 $keep 项，省略 ${source.length() - keep} 项"
        }
        return result
    }

    private fun shrinkString(
        value: String,
        path: String,
        budget: Budget,
        notes: MutableList<String>,
    ): String {
        if (value.length <= budget.maxStringChars) return value
        val head = value.take(KEEP_HEAD_CHARS)
        val tail = value.takeLast(KEEP_TAIL_CHARS)
        notes += "$path 字符串 ${value.length} → ${head.length + tail.length} 字符"
        return "$head\n…[已省略中间 ${value.length - head.length - tail.length} 字符]…\n$tail"
    }

    private fun compactText(content: String): String {
        val head = content.take(KEEP_HEAD_CHARS)
        val tail = content.takeLast(KEEP_TAIL_CHARS)
        val omitted = content.length - head.length - tail.length
        // 末尾换行只是上一行的终止符，不另起一行；否则 9999 行会被多报成「共约 10000 行」。
        val lineCount = content.count { it == '\n' } + if (content.endsWith('\n')) 0 else 1
        val errors = extractErrors(content)
        return buildString {
            append(head)
            append("\n\n…[已省略中间 ${omitted} 字符（共约 ${lineCount} 行）；需要完整内容时用对应工具分段读取或重查]…\n")
            if (errors.isNotEmpty()) {
                append("\n⚠️ 关键错误/异常（节选）：\n")
                errors.forEach { append("- ").append(it).append('\n') }
            }
            append('\n')
            append(tail)
        }
    }

    private fun extractErrors(content: String): List<String> {
        val hits = mutableListOf<String>()
        for (line in content.lineSequence()) {
            if (ERROR_PATTERN.containsMatchIn(line)) {
                val trimmed = line.trim().take(MAX_ERROR_LINE_CHARS)
                if (trimmed.isNotEmpty()) hits += trimmed
                if (hits.size >= MAX_ERROR_LINES) break
            }
        }
        return hits
    }
}
