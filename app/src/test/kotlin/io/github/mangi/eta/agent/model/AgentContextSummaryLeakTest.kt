package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真机 bug 回归：摘要任务的提问/响应绝不进可见消息流与主请求。
 *
 * 真机实测（conv-6a9cd4e4 / run-64387840）：摘要模型把压缩指令原文回显进了摘要尾部，
 * 归档卡（`_eta_context_summary`）随 history 进入下一轮主请求，主模型把卡尾的
 * 「请仅根据以上对话历史生成摘要…只输出摘要正文」当成现行任务，于是用户正常提问
 * （"左右滑动的振动都没有了…"）却收到一篇新摘要当回复（"思考 1 次 + 摘要当回复"）。
 */
class AgentContextSummaryLeakTest {

    private val config = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture",
        systemPrompt = "固定约束", contextWindow = 128_000,
    )

    private fun provider(block: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse) =
        object : AgentProviderClient {
            override val id = "fixture"
            override val capabilities = ProviderCapabilities(
                EndpointKind.CHAT_COMPLETIONS, true, true, true, true, false, false,
            )

            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse = block(request, onEvent)
        }

    private fun response(text: String, stop: String = "stop") = ProviderResponse(
        JSONObject().put("role", "assistant").put("content", text).put("finish_reason", stop),
    )

    private fun history() = (1..6).flatMap { turn -> listOf(
        AgentModelClient.ConversationMessage("user", "问题 $turn"),
        AgentModelClient.ConversationMessage("assistant", "事实 $turn ".repeat(1000)),
    ) }

    private fun jsonHistory() = JSONArray().put(JSONObject().put("role", "system").put("content", "固定规则")).also {
        history().forEach { message -> it.put(AgentConversationCodec.toJsonObject(message)) }
    }

    /** 真机污染形态：摘要正文尾部带着完整指令回声（含 hasProtectedUser 句）。 */
    private fun contaminatedSummary(): String = buildString {
        append("# Eta 上下文摘要 · 图片渲染项目\n\n## 一、项目背景\n\n用户发现图片只显示占位符。\n")
        append("## 进度与剩余\n\n- 已完成：路由修复\n- 未完成：无\n- 当前可继续：是\n")
        append("\n## 关键实体与线索\n- 路径：/workspace/XunEr-agent\n")
        append('\n').append(AgentContextSummarizer.compactionPromptText(hasProtectedUser = true))
    }

    @Test
    fun summaryEchoOfCompactionPromptIsStrippedBeforeArchive() {
        // 模型把任务指令原文回显进摘要：归档卡必须剥掉指令，只留摘要正文。
        val snapshotMessages = mutableListOf<List<AgentModelClient.ConversationMessage>>()
        val session = AgentContextSession(
            config, jsonHistory(), 1, "operation",
            provider { request, _ ->
                if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                    response(contaminatedSummary())
                } else {
                    response("正常回复")
                }
            },
            AgentRunController(), { emptySet() }, {}, { snapshotMessages += it.messages },
        )
        session.compact(force = true)

        val summaryCard = snapshotMessages.single().single { it.contextSummary }
        assertTrue(summaryCard.content.contains("# Eta 上下文摘要"))
        assertTrue(summaryCard.content.contains("## 进度与剩余"))
        assertFalse(
            "归档卡不得携带摘要任务指令回声",
            summaryCard.content.contains(AgentContextSummarizer.COMPACTION_PROMPT_SIGNATURE),
        )
        assertFalse(summaryCard.content.contains("只输出摘要正文"))
        // 归档头与压缩标记信息仍在。
        assertTrue(summaryCard.content.contains("[Eta 上下文摘要 · 归档 fold-1"))
        assertEquals("fold-1", summaryCard.compactionArchiveId)
    }

    @Test
    fun truncatedPromptEchoIsAlsoStrippedFromSummary() {
        // 截断回显（指令只抄一半）同样必须清掉。
        val body = "摘要正文。\n## 进度与剩余\n- 已完成：X\n"
        val partial = body + "请仅根据以上对话历史生成摘要，不要调用任何工具，也不要继续执行任务。半截指令"
        assertEquals(body.trim(), AgentContextSummarizer.stripCompactionPromptEcho(partial))
    }

    @Test
    fun legacyContaminatedArchiveCardIsSanitizedInMainRequest() {
        // 存量污染归档卡（真机 fold-4 形态）：进主请求前就地净化，指令文本不得出现。
        val history = listOf(
            AgentModelClient.ConversationMessage(
                role = "assistant",
                content = contaminatedSummary(),
                contextSummary = true,
                compactedUserTurns = 261,
                summaryThroughUserTurn = 262,
                compactionArchiveId = "fold-4",
            ),
            AgentModelClient.ConversationMessage("user", "左右滑动的振动都没有了"),
            AgentModelClient.ConversationMessage("assistant", "好的"),
        )
        val messages = AgentPromptBuilder.buildInitialMessages(
            config = config, prompt = "继续", images = emptyList(), history = history,
            skillContext = io.github.mangi.eta.agent.skill.SkillContext.EMPTY,
        )
        val requestDump = messages.toString()
        assertFalse(requestDump.contains(AgentContextSummarizer.COMPACTION_PROMPT_SIGNATURE))
        assertFalse(requestDump.contains("只输出摘要正文"))
        // 摘要正文仍在（内部归档要继续供模型上下文）。
        assertTrue(requestDump.contains("# Eta 上下文摘要"))
        assertTrue(requestDump.contains("## 进度与剩余"))
    }

    @Test
    fun compactionPromptMessageNeverReachesMainRequest() {
        // 压缩摘要的提问（带标记或仅剩正文）都不进主请求 messages。
        val markerLeak = AgentConversationCodec.userTextMessage(
            AgentContextSummarizer.compactionPromptText(hasProtectedUser = true),
        ).put("_eta_compaction_prompt", true)
        val history = listOf(
            AgentModelClient.ConversationMessage("user", "正常问题"),
            AgentModelClient.ConversationMessage("assistant", "正常回答"),
            AgentModelClient.ConversationMessage(
                role = "user",
                content = AgentContextSummarizer.compactionPromptText(hasProtectedUser = true),
            ),
        )
        val messages = AgentPromptBuilder.buildInitialMessages(
            config = config, prompt = "真正的问题", images = emptyList(), history = history,
            skillContext = io.github.mangi.eta.agent.skill.SkillContext.EMPTY,
        )
        for (index in 0 until messages.length()) {
            val message = messages.getJSONObject(index)
            assertFalse(message.optBoolean("_eta_compaction_prompt"))
            assertFalse(AgentContextSummarizer.isCompactionPromptContent(message.optString("content")))
        }
        assertTrue(AgentContextSummarizer.isCompactionPromptContent(markerLeak.optString("content")))
        assertEquals("真正的问题", messages.getJSONObject(messages.length() - 1).getString("content"))
    }

    @Test
    fun compactionAfterContaminationKeepsPromptOutOfNextRunRequests() {
        // 端到端：压缩（模型回声污染）→ 下一轮主请求，断言提问/回声都进不了主请求 messages。
        val session = AgentContextSession(
            config, jsonHistory(), 1, "operation",
            provider { request, _ ->
                if (request.purpose == ProviderRequestPurpose.COMPACTION) response(contaminatedSummary())
                else response("针对用户问题的正常回复")
            },
            AgentRunController(), { emptySet() }, {}, {},
        )
        session.compact(force = true)
        // 下一轮请求装配（与 AgentModelClient.complete 相同入口）。
        val snapshot = checkNotNull(session.snapshot())
        val messages = AgentPromptBuilder.buildInitialMessages(
            config = config, prompt = "用户的新问题", images = emptyList(),
            history = snapshot.messages, skillContext = io.github.mangi.eta.agent.skill.SkillContext.EMPTY,
        )
        val chatDump = messages.toString()
        assertFalse(chatDump.contains(AgentContextSummarizer.COMPACTION_PROMPT_SIGNATURE))
        assertFalse(chatDump.contains("只输出摘要正文"))
        assertTrue("压缩标记信息仍在（归档卡 + 归档号）", chatDump.contains("fold-1"))
    }
}
