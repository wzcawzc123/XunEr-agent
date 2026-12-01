package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.archive.AgentLegacyConversationProjection
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentConversationCodecTest {
    @Test
    fun redactedArgumentsPlaceholderIsPlainTextNotJson() {
        // 占位若长得像参数（旧形态 {"redacted":true} 是合法 JSON），弱模型会照抄成重放
        // （上游 Issue #323）；新占位必须是纯文本，让模型一眼识别为占位而非格式范例。
        val assistant = JSONObject()
            .put("role", "assistant")
            .put("content", JSONObject.NULL)
            .put(
                "tool_calls",
                JSONArray().put(
                    JSONObject()
                        .put("id", "call-1")
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "memory_write")
                                .put("arguments", """{"mode":"append","revision":"${"a".repeat(64)}","content":"x"}""")
                        )
                )
            )
        val toolResult = JSONObject()
            .put("role", "tool")
            .put("tool_call_id", "call-1")
            .put("content", "写入成功")

        val transcript = AgentConversationCodec.transcript(
            JSONArray().put(assistant).put(toolResult),
            0,
            setOf("call-1"),
        )

        val toolCallsJson = transcript.first { it.role == "assistant" }.toolCallsJson
        assertTrue(toolCallsJson.contains(AgentConversationCodec.REDACTED_ARGUMENTS_PLACEHOLDER))
        assertFalse("占位不得含 redacted 标记", toolCallsJson.contains("redacted"))
        assertFalse(
            "占位不得是合法 JSON",
            runCatching { JSONObject(AgentConversationCodec.REDACTED_ARGUMENTS_PLACEHOLDER) }.isSuccess,
        )
    }

    @Test
    fun legacyRedactedPlaceholdersAreNormalizedBeforeReachingModel() {
        listOf(
            """{"redacted":true}""",
            """{"redacted":"true"}""",
            """{"redacted":"null"}""",
            """{"_redacted":1,"_note":"x","_fields":"y"}""",
        ).forEach { legacy ->
            val assistant = JSONObject()
                .put("role", "assistant")
                .put("content", JSONObject.NULL)
                .put(
                    "tool_calls",
                    JSONArray().put(
                        JSONObject().put("id", "call-1").put("type", "function")
                            .put("function", JSONObject().put("name", "memory_write").put("arguments", legacy))
                    )
                )
            val durable = AgentConversationCodec.durableMessage(assistant)
            val replayed = AgentConversationCodec.toJsonObject(durable)
            val arguments = replayed.getJSONArray("tool_calls").getJSONObject(0)
                .getJSONObject("function").getString("arguments")
            assertEquals("旧占位 $legacy 必须被改写", AgentConversationCodec.REDACTED_ARGUMENTS_PLACEHOLDER, arguments)
        }
    }

    @Test
    fun ordinaryToolArgumentsSurviveRedactedNormalization() {
        val arguments = """{"revision":"${"b".repeat(64)}","mode":"append"}"""
        val assistant = JSONObject()
            .put("role", "assistant")
            .put("content", JSONObject.NULL)
            .put(
                "tool_calls",
                JSONArray().put(
                    JSONObject().put("id", "call-1").put("type", "function")
                        .put("function", JSONObject().put("name", "memory_write").put("arguments", arguments))
                )
            )
        val durable = AgentConversationCodec.durableMessage(assistant)
        val replayed = AgentConversationCodec.toJsonObject(durable)
        assertEquals(
            "正常参数不得被改写",
            arguments,
            replayed.getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function").getString("arguments"),
        )
    }

    @Test
    fun toolRoundTripPreservesReasoningContentForCompatibleProviders() {
        val assistant = AgentMessage.assistant(
            content = "",
            reasoningContent = "先分析工具参数",
            toolCalls = listOf(
                AgentModelClient.ToolCall(
                    id = "call-1",
                    name = "device_info",
                    argumentsJson = "{}",
                ),
            ),
        )

        val durable = AgentConversationCodec.durableMessage(assistant)
        val replayed = AgentConversationCodec.toAgentMessage(durable) as AgentMessage.Assistant

        assertEquals("先分析工具参数", replayed.reasoningContent)
        assertEquals("call-1", replayed.toolCalls.single().id)
    }

    @Test
    fun durableImageObservationNeverPersistsBase64Payload() {
        val message = AgentConversationCodec.durableMessage(
            AgentMessage.user(
                text = "屏幕观察",
                images = listOf(
                    AgentModelClient.ModelImage(
                        reference = "data:image/png;base64,${"A".repeat(20_000)}",
                        mimeType = "image/png",
                        bytes = 15_000,
                    ),
                ),
            ),
        )

        assertFalse(message.contentJson.contains("base64"))
        assertTrue(message.contentJson.contains("未写入持久会话"))
    }

    @Test
    fun ipcTranscriptHasHardBudgetAndNeverStartsWithOrphanToolResult() {
        val messages = buildList {
            repeat(20) { index ->
                add(
                    AgentModelClient.ConversationMessage(
                        role = "assistant",
                        content = "回答-$index-${"x".repeat(20_000)}",
                    ),
                )
                add(
                    AgentModelClient.ConversationMessage(
                        role = "tool",
                        toolCallId = "call-$index",
                        content = "结果-${"y".repeat(20_000)}",
                    ),
                )
            }
            add(AgentModelClient.ConversationMessage(role = "assistant", content = "最终答案"))
        }

        val encoded = AgentLegacyConversationProjection.encode(messages, AgentLegacyConversationProjection.DIRECT_CHARS)
        val decoded = AgentConversationCodec.decodeTranscript(encoded)

        assertTrue(encoded.length <= AgentLegacyConversationProjection.DIRECT_CHARS)
        assertTrue(decoded.isNotEmpty())
        assertFalse(decoded.first().role == "tool")
        assertTrue(decoded.first().content.contains("容量上限已压缩"))
        assertTrue(decoded.last().content.contains("最终答案"))
    }

    @Test
    fun conversationCheckpointPreservesEveryMessageBeyondLegacyBudget() {
        val messages = buildList {
            repeat(20) { index ->
                add(
                    AgentModelClient.ConversationMessage(
                        role = "assistant",
                        content = "回答-$index-${"x".repeat(20_000)}",
                    ),
                )
            }
            add(AgentModelClient.ConversationMessage(role = "user", content = "继续处理最新任务"))
        }

        val encoded = AgentConversationCodec.encodeConversationCheckpoint(messages)
        val decoded = AgentConversationCodec.decodeTranscript(encoded)

        assertTrue(encoded.length > 96_000)
        assertEquals(messages, decoded)
        assertEquals("继续处理最新任务", decoded.last().content)
    }

    @Test
    fun responsesOutputItemsStayInMemoryAndNeverEnterStableTranscript() {
        val source = AgentMessage.assistant(
            content = "完成",
            replayState = ProviderReplayState.OpenAiResponses(
                outputItemsJson = listOf(
                    JSONObject()
                        .put("type", "reasoning")
                        .put("encrypted_content", "opaque-secret")
                        .toString(),
                ),
            ),
        )
        assertNotNull(source.replayState)

        val stable = AgentConversationCodec.durableMessage(source)
        val encoded = AgentConversationCodec.encodeTranscriptForStorage(listOf(stable))
        assertFalse(encoded.contains("opaque-secret"))
        val replayed = AgentConversationCodec.toAgentMessage(stable) as AgentMessage.Assistant
        assertNull(replayed.replayState)
    }
}
