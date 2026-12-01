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
    fun sensitiveToolCallsArePrunedFromModelVisibleHistory() {
        // 真机实测（2026-12-01）：只把参数换成占位不够，模型会连占位文本当模板复制
        // （生成 {"arguments":"[敏感参数未写入持久会话]"}）。敏感调用必须整条从历史摘除。
        val user = AgentConversationCodec.durableMessage(
            JSONObject().put("role", "user").put("content", "更新记忆")
        )
        val assistant = AgentConversationCodec.durableMessage(
            JSONObject()
                .put("role", "assistant")
                .put("content", "好，我来更新。")
                .put(
                    "tool_calls",
                    JSONArray()
                        .put(
                            JSONObject().put("id", "call-sensitive").put("type", "function")
                                .put(
                                    "function",
                                    JSONObject().put("name", "memory_write")
                                        .put("arguments", AgentConversationCodec.REDACTED_ARGUMENTS_PLACEHOLDER),
                                )
                        )
                        .put(
                            JSONObject().put("id", "call-open").put("type", "function")
                                .put(
                                    "function",
                                    JSONObject().put("name", "web_search")
                                        .put("arguments", """{"query":"x"}"""),
                                )
                        )
                )
        )
        val sensitiveResult = AgentConversationCodec.durableMessage(
            JSONObject().put("role", "tool").put("tool_call_id", "call-sensitive")
                .put("content", "[敏感工具参数与原始结果仅供当前回合使用，未写入持久会话]")
        )
        val openResult = AgentConversationCodec.durableMessage(
            JSONObject().put("role", "tool").put("tool_call_id", "call-open").put("content", "结果")
        )

        val pruned = AgentConversationCodec.pruneSensitiveToolCalls(
            listOf(user, assistant, sensitiveResult, openResult)
        )

        assertEquals("user + assistant + 非敏感结果", 3, pruned.size)
        val keptAssistant = pruned.first { it.role == "assistant" }
        val keptCalls = JSONArray(keptAssistant.toolCallsJson)
        assertEquals("只剩非敏感调用", 1, keptCalls.length())
        assertEquals("web_search", keptCalls.getJSONObject(0).getJSONObject("function").getString("name"))
        assertEquals("content 保留", "好，我来更新。", keptAssistant.content)
        assertFalse("敏感结果被摘除", pruned.any { it.toolCallId == "call-sensitive" })
        assertTrue("非敏感结果保留", pruned.any { it.toolCallId == "call-open" })
    }

    @Test
    fun purelySensitiveAssistantMessageIsDroppedEntirely() {
        // assistant 只有敏感调用、没有正文：整条消息丢掉，模型历史里不留任何痕迹。
        val callOnly = AgentConversationCodec.durableMessage(
            JSONObject()
                .put("role", "assistant")
                .put("content", JSONObject.NULL)
                .put(
                    "tool_calls",
                    JSONArray().put(
                        JSONObject().put("id", "call-1").put("type", "function")
                            .put(
                                "function",
                                JSONObject().put("name", "memory_write")
                                    .put("arguments", AgentConversationCodec.REDACTED_ARGUMENTS_PLACEHOLDER),
                            )
                    )
                )
        )
        val result = AgentConversationCodec.durableMessage(
            JSONObject().put("role", "tool").put("tool_call_id", "call-1")
                .put("content", "[敏感工具参数与原始结果仅供当前回合使用，未写入持久会话]")
        )

        val pruned = AgentConversationCodec.pruneSensitiveToolCalls(listOf(callOnly, result))

        assertTrue("敏感调用与其结果都应消失", pruned.isEmpty())
    }

    @Test
    fun dynamicallySensitiveSetDeviceStateIsPrunedByPlaceholder() {
        // set_device_state 不在 AgentSensitiveToolPolicy 名单，但执行路径会标
        // ToolResult(sensitive=true)（AgentLocalTools 的 DEVICE_SENSITIVE_ACTION 判定）→
        // transcript 已脱敏。prune 必须靠「已脱敏的 arguments 占位」识别它，仅按名字判会残留骨架。
        val assistant = AgentConversationCodec.durableMessage(
            JSONObject()
                .put("role", "assistant")
                .put("content", JSONObject.NULL)
                .put(
                    "tool_calls",
                    JSONArray().put(
                        JSONObject().put("id", "call-dev").put("type", "function")
                            .put(
                                "function",
                                JSONObject().put("name", "set_device_state")
                                    .put("arguments", AgentConversationCodec.REDACTED_ARGUMENTS_PLACEHOLDER),
                            )
                    )
                )
        )
        val result = AgentConversationCodec.durableMessage(
            JSONObject().put("role", "tool").put("tool_call_id", "call-dev")
                .put("content", "[敏感工具参数与原始结果仅供当前回合使用，未写入持久会话]")
        )

        val pruned = AgentConversationCodec.pruneSensitiveToolCalls(listOf(assistant, result))

        assertTrue("动态敏感调用与其结果都应消失", pruned.isEmpty())
    }

    @Test
    fun emptyOrMissingArgumentsToolCallsAreNotPruned() {
        // 不能因 arguments 缺失或为空对象而误删正常的无参工具。
        listOf(
            JSONObject().put("id", "call-1").put("type", "function")
                .put("function", JSONObject().put("name", "device_status").put("arguments", "{}")),
            JSONObject().put("id", "call-2").put("type", "function")
                .put("function", JSONObject().put("name", "device_status")),
        ).forEach { call ->
            val assistant = AgentConversationCodec.durableMessage(
                JSONObject().put("role", "assistant").put("content", JSONObject.NULL)
                    .put("tool_calls", JSONArray().put(call))
            )
            val pruned = AgentConversationCodec.pruneSensitiveToolCalls(listOf(assistant))
            assertEquals("空参数调用 ${call.getString("id")} 不得被误删", 1, pruned.size)
        }
    }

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
            val function = replayed.getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function")
            assertFalse("旧占位 $legacy 的 arguments 必须被摘除", function.has("arguments"))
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
