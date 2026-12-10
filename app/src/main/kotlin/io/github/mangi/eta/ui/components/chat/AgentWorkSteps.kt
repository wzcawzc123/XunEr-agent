package io.github.mangi.eta.ui.components.chat

import androidx.compose.runtime.Immutable
import android.content.Context
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.media.ImageDisplayPayload
import io.github.mangi.eta.agent.media.ImageDisplayStore
import io.github.mangi.eta.agent.web.HavenSearch
import io.github.mangi.eta.agent.web.ImageSearch
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.ThinkingMessageUi
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi

/** 工作过程卡片内的一个时间线节点：单条消息，或连续调用同一工具形成的分组。 */
@Immutable
internal sealed interface AgentWorkStep {
    val key: String

    data class Single(val message: AgentChatMessageUi) : AgentWorkStep {
        override val key: String = message.id
    }

    data class ToolGroup(
        val toolName: String,
        val calls: List<ToolActivityMessageUi>,
    ) : AgentWorkStep {
        override val key: String = "group-${calls.first().id}"
        val running: Boolean get() = calls.any { it.status == ToolActivityStatusUi.Running }
        val failedCount: Int get() = calls.count { it.status == ToolActivityStatusUi.Failed }
    }
}

/**
 * Agent 常连续读取多个文件或多次观察屏幕；同名工具连续出现时合并为一个节点，
 * 时间线只保留“做了什么”的层级，细节按需展开。浏览器条目携带实时预览，保持独立。
 */
internal fun List<AgentChatMessageUi>.toWorkSteps(): List<AgentWorkStep> = buildList {
    val run = mutableListOf<ToolActivityMessageUi>()

    fun flushRun() {
        when (run.size) {
            0 -> Unit
            1 -> add(AgentWorkStep.Single(run.single()))
            else -> add(AgentWorkStep.ToolGroup(toolName = run.first().toolName, calls = run.toList()))
        }
        run.clear()
    }

    this@toWorkSteps.forEach { message ->
        if (message is ToolActivityMessageUi && message.toolName !in UNGROUPED_TOOLS &&
            !message.isImageDisplayTool()
        ) {
            if (run.isNotEmpty() && run.first().toolName != message.toolName) flushRun()
            run += message
        } else {
            flushRun()
            add(AgentWorkStep.Single(message))
        }
    }
    flushRun()
}

private val UNGROUPED_TOOLS = setOf("browser_use", "subagent")

/**
 * 需要在消息流里渲染成独立卡片的工具：不能被收进「工作过程」折叠块或同名工具分组，
 * 否则卡片永远不可见（v5.9.0 真机 bug；haven_search 首版又踩了一次）。
 *
 * **新增任何卡片类工具，必须同时登记两处**：[isImageDisplayTool]（本函数，决定是否折叠）
 * 与 `ChatMessageItem` 的卡片分发 when（决定渲染哪个卡片）。只加一处不会显示。
 *
 * 判定按 **payload 的 card 标记**而非「有没有负载」（5.12.5 起）：
 * 每次读图都会留一条负载供工具块展开查看，但只有 card=true 的才外露成卡片；
 * card=false（模型判断「这张我自己看」）走普通工具行，和工作块里其它调用一样。
 *
 * 搜图与影片检索是独立 payload 体系，它们本身就是用户要看的结果，始终外露。
 *
 * 性能：本判定在时间线每次重组都会对全部工具消息求值，payload 解码（JSON 解析）
 * 不能对每条命令都跑——先做廉价子串预筛，命中 `images` 键才真正解码。
 */
internal fun ToolActivityMessageUi.isImageDisplayTool(): Boolean =
    ImageSearch.isTool(toolName) || HavenSearch.isTool(toolName) ||
        imageDisplayPayload()?.card == true

/** 解码一次展示负载；非图片工具或解码失败返回 null。 */
internal fun ToolActivityMessageUi.imageDisplayPayload(): ImageDisplayPayload? {
    // 闸门一：只有读图工具能产生展示负载。command 通道是所有工具共用的，
    // 终端等工具的 command 由模型自由填写，形状与本负载相同，
    // 不按 toolName 拦掉就等于把「任意本地路径渲染成图片卡片」的口子敞开。
    if (toolName !in ImageDisplayPayload.TOOL_NAMES) return null
    val raw = command ?: return null
    if (!raw.contains(IMAGE_PAYLOAD_HINT)) return null
    // 闸门二：负载自称的来源必须与实际工具名一致（read_image 的负载不能由 read_images 冒充）。
    return ImageDisplayPayload.decode(raw)
        ?.takeIf { it.source == toolName && it.images.isNotEmpty() }
}

/**
 * 闸门三（卡片专用）：[imageDisplayPayload] 通过后，还要确认 card=true 且每张图都落在
 * [ImageDisplayStore] 的管理目录内——只有本应用自己落盘的路径才允许被渲染、保存、分享。
 *
 * 不要求文件存在：被清理掉的过期图片仍要由卡片显示「已过期」占位。
 */
internal fun ToolActivityMessageUi.imageDisplayCardPayload(context: Context): ImageDisplayPayload? =
    imageDisplayPayload()?.takeIf { payload ->
        payload.card && payload.images.all { ImageDisplayStore.isManagedPath(context, it.filePath) }
    }

private const val IMAGE_PAYLOAD_HINT = "\"images\""

/** 折叠后的工作过程摘要所需计数。 */
internal data class AgentWorkSummary(
    val thinkingCount: Int,
    val toolCount: Int,
    val failedCount: Int,
)

internal fun List<AgentChatMessageUi>.workSummary(): AgentWorkSummary = AgentWorkSummary(
    thinkingCount = count { it is ThinkingMessageUi },
    toolCount = count { it is ToolActivityMessageUi },
    failedCount = count { it is ToolActivityMessageUi && it.status == ToolActivityStatusUi.Failed },
)

/**
 * 折叠行下方的一行结果。成功的常态结果（如“完成”）不占行；终端输出取最后一行，
 * 因为命令的结论通常在末尾；失败去掉重复的“失败”前缀与日志用的 code= 尾巴。
 */
internal fun ToolActivityMessageUi.outcomeLine(): String? {
    val summary = resultSummary?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val lines = summary.lines().map(String::trim).filter(String::isNotEmpty)
    val head = lines.firstOrNull() ?: return null
    return when (status) {
        ToolActivityStatusUi.Running -> null
        ToolActivityStatusUi.Failed, ToolActivityStatusUi.Unknown -> {
            val detail = lines.drop(1).lastOrNull { it != TRUNCATION_MARK }
            stripAnyPrefix(head, failurePrefixes())
                .substringBefore(FAILURE_CODE_SEPARATOR)
                .takeIf { it.isNotBlank() && it !in failureLabels() }
                ?: detail
        }
        ToolActivityStatusUi.Success -> {
            val output = lines.drop(1).lastOrNull { it != TRUNCATION_MARK }
            when {
                output != null -> output
                head in trivialSuccessLabels() -> null
                else -> stripAnyPrefix(head, successPrefixes()).takeIf { it.isNotBlank() }
            }
        }
    }
}

private fun stripAnyPrefix(text: String, prefixes: List<String>): String {
    for (prefix in prefixes) {
        if (text.startsWith(prefix)) return text.removePrefix(prefix)
    }
    return text
}

private fun failureLabels(): Set<String> = setOf(
    "失败",
    "失敗",
    "Failed",
    AppStrings.get(R.string.workstep_failure_label, "失败"),
)

private fun failurePrefixes(): List<String> = failureLabels().map { "$it · " }

private fun trivialSuccessLabels(): Set<String> = setOf(
    "完成",
    "执行完成",
    "執行完成",
    "Done",
    "Completed",
    AppStrings.get(R.string.workstep_success_label, "完成"),
    AppStrings.get(R.string.workstep_exec_done_label, "执行完成"),
)

private fun successPrefixes(): List<String> = listOf(
    "完成 · ",
    "Done · ",
    "Completed · ",
    "${AppStrings.get(R.string.workstep_success_label, "完成")} · ",
).distinct()

// 与 Runtime 侧结果摘要的固定格式对应，同时兼容历史多语言持久化记录。
private const val FAILURE_CODE_SEPARATOR = " · code="
private const val TRUNCATION_MARK = "…"
