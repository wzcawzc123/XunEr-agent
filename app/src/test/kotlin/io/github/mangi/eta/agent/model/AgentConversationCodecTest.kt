package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.archive.AgentLegacyConversationProjection
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentConversationCodecTest {
    private fun call(id: String, name: String, arguments: String = "{}") =
        AgentModelClient.ToolCall(id = id, name = name, argumentsJson = arguments)

    private fun assistantMsg(content: String, vararg calls: AgentModelClient.ToolCall) =
        AgentConversationCodec.durableMessage(
            AgentMessage.assistant(content = content, toolCalls = calls.toList()),
        )

    private fun toolMsg(id: String, content: String) =
        AgentConversationCodec.durableMessage(AgentMessage.ToolResult(toolCallId = id, content = content))

    private fun userMsg(content: String) =
        AgentConversationCodec.durableMessage(AgentMessage.userText(content))

    @Test
    fun sensitiveToolCallsArePrunedFromModelVisibleHistory() {
        // 真机实测（2026-12-01）：只把参数换成占位不够，模型会连占位文本当模板复制
        // （生成 {"arguments":"[敏感参数未写入持久会话]"}）。敏感调用必须整条从历史摘除。
        val user = userMsg("更新记忆")
        val assistant = assistantMsg(
            "好，我来更新。",
            call("call-sensitive", "memory_write", AgentConversationCodec.REDACTED_ARGUMENTS_PLACEHOLDER),
            call("call-open", "web_search", """{"query":"x"}"""),
        )
        val sensitiveResult = toolMsg(
            "call-sensitive",
            "[敏感工具参数与原始结果仅供当前回合使用，未写入持久会话]",
        )
        val openResult = toolMsg("call-open", "结果")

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
        val callOnly = assistantMsg(
            "",
            call("call-1", "memory_write", AgentConversationCodec.REDACTED_ARGUMENTS_PLACEHOLDER),
        )
        val result = toolMsg("call-1", "[敏感工具参数与原始结果仅供当前回合使用，未写入持久会话]")

        val pruned = AgentConversationCodec.pruneSensitiveToolCalls(listOf(callOnly, result))

        assertTrue("敏感调用与其结果都应消失", pruned.isEmpty())
    }

    @Test
    fun dynamicallySensitiveSetDeviceStateIsPrunedByPlaceholder() {
        // set_device_state 不在 AgentSensitiveToolPolicy 名单，但执行路径会标
        // ToolResult(sensitive=true)（AgentLocalTools 的 DEVICE_SENSITIVE_ACTION 判定）→
        // transcript 已脱敏。prune 必须靠「已脱敏的 arguments 占位」识别它，仅按名字判会残留骨架。
        val assistant = assistantMsg(
            "",
            call("call-dev", "set_device_state", AgentConversationCodec.REDACTED_ARGUMENTS_PLACEHOLDER),
        )
        val result = toolMsg("call-dev", "[敏感工具参数与原始结果仅供当前回合使用，未写入持久会话]")

        val pruned = AgentConversationCodec.pruneSensitiveToolCalls(listOf(assistant, result))

        assertTrue("动态敏感调用与其结果都应消失", pruned.isEmpty())
    }

    @Test
    fun emptyOrMissingArgumentsToolCallsAreNotPruned() {
        // 不能因 arguments 缺失或为空对象而误删正常的无参工具。
        // 强类型消息模型下 arguments 永远存在（空串归一为 {}），因此只需覆盖空对象这一形态。
        listOf("{}", "").forEach { arguments ->
            val assistant = assistantMsg("", call("call-1", "device_status", arguments))
            val pruned = AgentConversationCodec.pruneSensitiveToolCalls(listOf(assistant))
            assertEquals("空参数调用（arguments=$arguments）不得被误删", 1, pruned.size)
        }
    }

    @Test
    fun prunedMessageLeavesNoEmptyToolCallsKey() {
        // assistant 有正文 + 全敏感调用：prune 后不得留下 "tool_calls":[] 空数组（严格端点可能拒绝）。
        val assistant = assistantMsg(
            "我来更新记忆。",
            call("call-1", "memory_write", AgentConversationCodec.REDACTED_ARGUMENTS_PLACEHOLDER),
        )
        val pruned = AgentConversationCodec.pruneSensitiveToolCalls(listOf(assistant))
        assertEquals(1, pruned.size)
        assertEquals("正文保留", "我来更新记忆。", pruned[0].content)
        assertEquals("tool_calls 不留空数组", "", pruned[0].toolCallsJson)
        val json = AgentConversationCodec.toHistoryEntryJson(pruned[0])
        assertTrue("请求里不得出现 tool_calls 键", !json.has("tool_calls"))
    }

    @Test
    fun multiKeyRedactedPayloadIsNotTreatedAsPlaceholder() {
        // 与 AgentToolCallValidator.isRedactedPayload 口径收敛：单键才是占位，
        // 多键（redacted 混入真实字段）视为真参数，不被当占位摘除。
        val multiKey = """{"redacted":true,"mode":"append"}"""
        assertTrue(!AgentConversationCodec.isRedactedArgumentsValue(JSONObject(multiKey)))
        val assistant = assistantMsg("", call("call-1", "web_search", multiKey))
        val pruned = AgentConversationCodec.pruneSensitiveToolCalls(listOf(assistant))
        assertEquals("多键载荷不得被当占位摘除", 1, pruned.size)
    }

    @Test
    fun historyProjectionKeepsContentForAllSensitiveCalls() {
        // 与 prune 语义对齐：全敏感 + 有正文 → 保留正文只清骨架，不替换叙述。
        val assistant = assistantMsg(
            "我已经调用工具处理过了。",
            call("call-1", "memory_write", AgentConversationCodec.REDACTED_ARGUMENTS_PLACEHOLDER),
        )
        val projected = AgentConversationCodec.projectForHistoryRead(assistant)
        assertEquals("正文不得被替换", "我已经调用工具处理过了。", projected.content)
        assertEquals("骨架清除", "", projected.toolCallsJson)
    }

    @Test
    fun rejectedResultBecomesGuidanceEventAcrossTurns() {
        // 分发层拒绝（TRUNCATED_TOOL_CALL）的结果是系统文案、零敏感：脱敏层保留，
        // prune 转成文字事件，模型跨回合仍能看到「上次被拒、错误码为何」。
        val rejectedResult = """{"ok":false,"code":"TRUNCATED_TOOL_CALL","message":"输出被截断，调用未执行"}"""
        val transcript = AgentConversationCodec.transcript(
            messages = listOf(
                AgentMessage.assistant(
                    toolCalls = listOf(
                        call("call-1", "set_device_state", """{"target":"location","enabled":true}"""),
                    ),
                ),
                AgentMessage.ToolResult(toolCallId = "call-1", content = rejectedResult),
            ),
            startIndex = 0,
            sensitiveToolCallIds = setOf("call-1"),
        )
        val resultText = transcript.first { it.role == "tool" }.content
        assertTrue("拒绝结果应保留错误码: $resultText", resultText.contains("TRUNCATED_TOOL_CALL"))
        assertTrue("拒绝结果不含敏感参数", !resultText.contains("location"))

        val pruned = AgentConversationCodec.pruneSensitiveToolCalls(transcript)
        assertTrue("应有文字事件", pruned.any {
            it.role == "assistant" && it.content.contains("TRUNCATED_TOOL_CALL")
        })
        assertTrue("骨架不得残留", pruned.none { it.content.contains("location") })
    }

    @Test
    fun rejectedErrorCodeCoversDispatchGatesButNotExecutionFailures() {
        listOf("ROOT_REQUIRED", "MCP_CALL_FAILED", "UNKNOWN_TOOL", "DISPLAY_UNAVAILABLE",
            "CALENDAR_PERMISSION_REQUIRED", "NOTIFICATION_ACCESS_REQUIRED", "APP_USAGE_ACCESS_REQUIRED",
            "ENTRY_SURFACE_NOT_READY", "LSPOSED_REQUIRED", "TERMINAL_TOOLS_DISABLED", "UNKNOWN_MCP_TOOL").forEach {
            assertEquals(it, AgentConversationCodec.rejectedErrorCode("""{"ok":false,"code":"$it","message":"系统文案"}"""))
        }
        listOf("INVALID_ARGUMENT", "TOOL_ERROR", "CANCELLED", "FILE_CHANGED", "OBSERVATION_FAILED").forEach {
            assertNull("执行失败不得放行", AgentConversationCodec.rejectedErrorCode("""{"ok":false,"code":"$it","message":"可能含参数回显"}"""))
        }
        assertNull("成功结果不是拒绝", AgentConversationCodec.rejectedErrorCode("""{"ok":true}"""))
    }

    @Test
    fun redactedArgumentsPlaceholderIsPlainTextNotJson() {
        // 占位若长得像参数（旧形态 {"redacted":true} 是合法 JSON），弱模型会照抄成重放
        // （上游 Issue #323）；新占位必须是纯文本，让模型一眼识别为占位而非格式范例。
        val transcript = AgentConversationCodec.transcript(
            messages = listOf(
                AgentMessage.assistant(
                    toolCalls = listOf(
                        call(
                            "call-1",
                            "memory_write",
                            """{"mode":"append","revision":"${"a".repeat(64)}","content":"x"}""",
                        ),
                    ),
                ),
                AgentMessage.ToolResult(toolCallId = "call-1", content = "写入成功"),
            ),
            startIndex = 0,
            sensitiveToolCallIds = setOf("call-1"),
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
            val durable = assistantMsg("", call("call-1", "memory_write", legacy))
            val replayed = AgentConversationCodec.toHistoryEntryJson(durable)
            val function = replayed.getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function")
            assertFalse("旧占位 $legacy 的 arguments 必须被摘除", function.has("arguments"))
        }
    }

    @Test
    fun ordinaryToolArgumentsSurviveRedactedNormalization() {
        val arguments = """{"revision":"${"b".repeat(64)}","mode":"append"}"""
        val durable = assistantMsg("", call("call-1", "memory_write", arguments))
        val replayed = AgentConversationCodec.toHistoryEntryJson(durable)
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
