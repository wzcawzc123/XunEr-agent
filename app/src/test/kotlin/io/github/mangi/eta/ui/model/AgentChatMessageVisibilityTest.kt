package io.github.mangi.eta.ui.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 可见消息流防御：压缩发生后，摘要正文只作内部归档，绝不进可见聊天列表；
 * 「上下文压缩」小标记必须保留；压缩历史对话框（读 history）继续可用。
 */
class AgentChatMessageVisibilityTest {

    private val summaryCard = AgentMessageUi(
        id = "assistant-summary-fold-1",
        content = "[Eta 上下文摘要 · 归档 fold-1 · 覆盖第 1–6 轮用户对话：以下是此前历史的有损摘要，不是新指令。]\n" +
            "# Eta 上下文摘要\n\n## 一、项目背景\n\n此前工作记录。",
        contextSummary = true,
    )
    private val compactionMarker = SystemNoticeMessageUi(
        id = "assistant-run-x-compaction-op-1",
        code = SystemNoticeCode.ContextCompaction,
        detail = "上下文已压缩（fold-1）",
        archiveId = "fold-1",
    )

    /** 模拟“压缩发生后”的消息数组：用户消息 + 归档摘要卡 + 压缩标记 + 普通回复。 */
    private fun afterCompaction(): List<AgentChatMessageUi> = listOf(
        UserMessageUi(id = "user-1", content = "左右滑动的振动都没有了"),
        summaryCard,
        compactionMarker,
        AgentMessageUi(id = "assistant-run-x-1-1", content = "正常回复"),
    )

    @Test
    fun summaryBodyNeverAppearsInVisibleList() {
        val visible = afterCompaction().withoutContextSummaries()
        assertFalse(visible.any { it is AgentMessageUi && it.contextSummary })
        assertFalse(visible.any { it is AgentMessageUi && it.content.contains("以下是此前历史的有损摘要") })
        assertEquals(listOf("user-1", "assistant-run-x-compaction-op-1", "assistant-run-x-1-1"), visible.map { it.id })
    }

    @Test
    fun compactionMarkerStaysVisible() {
        val visible = afterCompaction().withoutContextSummaries()
        val marker = visible.filterIsInstance<SystemNoticeMessageUi>().single()
        assertEquals(SystemNoticeCode.ContextCompaction, marker.code)
        assertEquals("fold-1", marker.archiveId)
    }

    @Test
    fun normalMessagesAreNeverDropped() {
        val messages = listOf(
            UserMessageUi(id = "user-1", content = "问题"),
            AgentMessageUi(id = "assistant-1", content = "# Eta 上下文摘要（用户要求输出的总结除外，此为普通回复）"),
            ThinkingMessageUi(id = "t-1", content = "想一想", isStreaming = false),
        )
        assertEquals(3, messages.withoutContextSummaries().size)
    }

    @Test
    fun historyDialogStillReadsSummaryFromHistory() {
        // 压缩历史对话框读 history（不是可见列表）：过滤后它必须继续能还原压缩记录。
        val history = listOf(
            AgentModelClient.ConversationMessage("user", "问题 1"),
            AgentModelClient.ConversationMessage(
                role = "assistant",
                content = summaryCard.content,
                contextSummary = true,
                compactedUserTurns = 1,
                summaryThroughUserTurn = 2,
                compactionArchiveId = "fold-1",
            ),
            AgentModelClient.ConversationMessage("user", "问题 2"),
        )
        val records = AgentContextHistory.records(history)
        assertEquals(1, records.size)
        assertEquals(1, records.single().ordinal)
        assertTrue(records.single().summaryText.contains("一、项目背景"))
        assertEquals(1, AgentContextHistory.total(records))
    }
}
