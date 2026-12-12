package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.catalog.AgentConversationToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelExecutionException
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.AssistantBlockKind
import io.github.mangi.eta.agent.model.provider.AssistantStopReason
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentRuntimeRunExecutor
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AgentContextCompactionTest {
    @Test
    fun automaticScreenContentIsNotCopiedIntoCompactionInput() {
        val messages = typedHistory()
        val user = AssistantScreenContextProjection.attach(
            AgentMessage.userText("保留最新问题"),
            "PRIVATE_AUTOMATIC_SCREEN_CONTENT",
        )
        messages += user
        val compacted = AgentContextCompactor(
            config,
            provider { request, _ ->
                assertFalse(request.messages.toString().contains("PRIVATE_AUTOMATIC_SCREEN_CONTENT"))
                response("已完成此前的任务。")
            },
            AgentRunController(),
        ).compact(messages, 1, emptySet())
        assertFalse(
            AgentConversationCodec.encodeTranscriptForStorage(
                AgentConversationCodec.transcript(compacted, 1),
            ).contains("PRIVATE_AUTOMATIC_SCREEN_CONTENT"),
        )
        assertTrue(AssistantScreenContextProjection.project(compacted).toString().contains("PRIVATE_AUTOMATIC_SCREEN_CONTENT"))
    }

    private val config = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid",
        apiKey = "fixture",
        model = "fixture",
        systemPrompt = "固定约束",
        contextWindow = 128_000,
    )

    @Test
    fun largeHistoryWithoutUsageDoesNotTriggerCompaction() {
        val original = "历史事实".repeat(40_000)
        var requests = 0
        val result = AgentModelClient.complete(
            config,
            "继续",
            AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = listOf(AgentModelClient.ConversationMessage("assistant", original)),
            provider = provider { request, _ ->
                requests++
                assertEquals(ProviderRequestPurpose.CHAT, request.purpose)
                assertTrue(request.messages.toString().contains(original))
                response("完成")
            },
        )
        assertEquals(1, requests)
        assertNull(result.contextSnapshot)
    }

    @Test
    fun interruptedToolBatchKeepsCompletedResultAndMarksOnlyUnknownResults() {
        val call = AgentModelClient.ConversationMessage(
            "assistant",
            "",
            toolCallsJson = """[
            {"id":"a","type":"function","function":{"name":"fixture","arguments":"{}"}},
            {"id":"b","type":"function","function":{"name":"fixture","arguments":"{}"}}]""",
        )
        val completed = AgentModelClient.ConversationMessage("tool", "真实完成结果", toolCallId = "a")
        val restored = AgentToolBatchRecovery.completeInterrupted(listOf(call, completed))
        assertEquals(completed, restored[1])
        assertEquals("b", restored.last().toolCallId)
        assertTrue(restored.last().content.contains("TOOL_INTERRUPTED"))
        assertEquals(restored, AgentToolBatchRecovery.completeInterrupted(restored))
    }

    @Test
    fun automaticCompactionPreservesIncrementalTranscriptAndLatestRequest() {
        val history = (1..8).flatMap { turn ->
            listOf(
                AgentModelClient.ConversationMessage("user", "第 $turn 个任务"),
                AgentModelClient.ConversationMessage("assistant", "事实 $turn ".repeat(2200)),
            )
        }
        val events = mutableListOf<AgentEvent>()
        var summaries = 0
        val snapshots = mutableListOf<AgentContextSnapshot>()
        val provider = provider { request, emit ->
            if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                summaries++
                assertTrue(request.effectiveTools.isNotEmpty())
                response("已完成前面的任务，继续处理最新请求。")
            } else {
                assertTrue(request.messages.toString().contains("最新请求必须保留"))
                assertTrue(request.messages.toString().contains("固定约束"))
                emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 45_000)))
                response("完成最新请求")
            }
        }
        val result = AgentModelClient.complete(
            config.copy(contextWindow = 50_000),
            "最新请求必须保留",
            AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history,
            provider = provider,
            onContextSnapshot = snapshots::add,
            onEvent = events::add,
        )
        assertTrue(summaries > 0)
        assertEquals(listOf("完成最新请求"), result.transcript.map { it.content })
        val snapshot = checkNotNull(result.contextSnapshot)
        assertTrue(snapshot.messages.any { it.contextSummary })
        assertEquals("最新请求必须保留", snapshot.messages.last().content)
        assertEquals(9, snapshot.consumedUserTurns)
        assertTrue(events.filterIsInstance<AgentEvent.ContextCompaction>().any { it.phase == "completed" })
        assertTrue(snapshots.all { AgentContextSnapshot.decode(it.encode()) == it })
    }

    @Test
    fun manualCompactionDoesNotCreateUserOrAssistantTranscript() {
        val result = AgentModelClient.complete(
            config,
            "",
            AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history(),
            compactOnly = true,
            provider = provider { request, _ ->
                assertEquals(ProviderRequestPurpose.COMPACTION, request.purpose)
                response("历史工作已完成，保留后续问题。")
            },
        )
        assertTrue(result.transcript.isEmpty())
        assertEquals("", result.content)
        assertNotNull(result.contextSnapshot)
        assertTrue(result.contextSnapshot!!.messages.none { it.role == "user" && it.content.isBlank() })
    }

    @Test
    fun truncatedSummaryNeverReplacesOriginalContext() {
        val original = typedHistory()
        val before = original.toList()
        val session = AgentContextSession(
            config,
            original,
            1,
            "operation",
            provider { _, _ -> response("半截摘要", "length") },
            AgentRunController(),
            { emptySet() },
            {},
            { fail("不应提交快照") },
        )
        assertThrows(AgentModelFailure::class.java) { session.compact(force = true) }
        assertEquals(before, original)
        assertNull(session.snapshot())
    }

    @Test
    fun cancellationAndPersistenceFailureKeepOriginalContext() {
        for (cancel in listOf(true, false)) {
            val original = typedHistory()
            val before = original.toList()
            val controller = AgentRunController()
            val session = AgentContextSession(
                config,
                original,
                1,
                "operation",
                provider { _, _ ->
                    if (cancel) controller.cancel()
                    response("有界摘要")
                },
                controller,
                { emptySet() },
                {},
                { throw IllegalStateException("fixture storage failure") },
            )
            assertThrows(Exception::class.java) { session.compact(force = true) }
            assertEquals(before, original)
            assertNull(session.snapshot())
        }
    }

    @Test
    fun summaryInputRedactsSensitiveToolsAndOpaqueReasoningAndImages() {
        val messages = mutableListOf<AgentMessage>(AgentMessage.system("规则"))
        messages += AgentMessage.userText("旧任务")
        val assistant = AgentMessage.assistant(
            content = "读取结果",
            reasoningContent = "PRIVATE_THINKING",
            toolCalls = listOf(AgentModelClient.ToolCall("sensitive", "read_secret", "SECRET_ARGUMENT")),
            replayState = ProviderReplayState.OpenAiResponses(
                outputItemsJson = listOf(JSONObject().put("encrypted", "OPAQUE_SECRET").toString()),
            ),
        )
        messages += assistant
        messages += AgentMessage.ToolResult(toolCallId = "sensitive", content = "SECRET_RESULT")
        history().mapNotNull(AgentConversationCodec::toAgentMessage).forEach(messages::add)
        val pending = AgentMessage.user(
            text = "瞬时观察",
            images = listOf(AgentModelClient.ModelImage("data:image/png;base64,PRIVATE_IMAGE", "image/png", 10)),
            origin = AgentUserTurnOrigin.OBSERVATION,
        )
        messages += pending
        val compacted = AgentContextCompactor(
            config,
            provider { request, _ ->
                val text = request.messages.toString()
                listOf("SECRET_ARGUMENT", "SECRET_RESULT", "PRIVATE_THINKING", "OPAQUE_SECRET", "PRIVATE_IMAGE").forEach {
                    assertFalse("摘要包含敏感数据 $it", text.contains(it))
                }
                response("已读取过信息，原始敏感结果未保留。")
            },
            AgentRunController(),
        ).compact(messages, 1, setOf("sensitive"))
        assertSame(pending, compacted.last())
        assertFalse(compacted.toString().contains("OPAQUE_SECRET"))
    }

    @Test
    fun toolBatchCannotBeSplitUntilEveryResultIsPresent() {
        val call = AgentMessage.assistant(
            toolCalls = listOf(
                AgentModelClient.ToolCall("a", "fixture", "{}"),
                AgentModelClient.ToolCall("b", "fixture", "{}"),
            ),
        )
        val messages = listOf(
            call,
            AgentMessage.ToolResult(toolCallId = "a", content = ""),
            AgentMessage.ToolResult(toolCallId = "b", content = ""),
            AgentMessage.userText("继续"),
        )
        assertFalse(AgentContextCompactor.canSplit(messages, 1))
        assertFalse(AgentContextCompactor.canSplit(messages, 2))
        assertTrue(AgentContextCompactor.canSplit(messages, 3))
    }

    @Test
    fun signedAnthropicToolRoundCannotCompactBeforeReturningToolResults() {
        val messages = typedHistory()
        messages += AgentMessage.userText("继续查询")
        val assistant = AgentMessage.Assistant(
            blocks = listOf(
                AgentAssistantBlock.Thinking(thinking = "", signature = "CURRENT_SIGNATURE"),
                AgentAssistantBlock.ToolCall(id = "toolu_current", name = "device_info", argumentsJson = "{}"),
            ),
            stopReason = AssistantStopReason.TOOL_USE,
            rawStopReason = "tool_use",
            replayState = ProviderReplayState.AnthropicSignedTurn(),
        )
        messages += assistant
        messages += AgentMessage.ToolResult(toolCallId = "toolu_current", content = "工具结果")
        val original = messages.toList()
        val session = AgentContextSession(
            config,
            messages,
            1,
            "operation",
            provider { _, _ ->
                fail("签名未用前不能改写历史")
                response("不应执行")
            },
            AgentRunController(),
            { emptySet() },
            {},
            { fail("不应提交快照") },
        )

        val failure = assertThrows(AgentModelFailure::class.java) {
            session.compact(force = true)
        }
        assertEquals("ANTHROPIC_THINKING_CONTEXT_LOCKED", failure.code)
        assertEquals(original, messages)
        assertNull(session.snapshot())
    }

    @Test
    fun compactionDropsCompletedAnthropicSignaturesAfterChangingPrefix() {
        val messages = typedHistory()
        messages += AgentMessage.userText("已完成的工具任务")
        val assistant = AgentMessage.Assistant(
            blocks = listOf(
                AgentAssistantBlock.Thinking(thinking = "", signature = "STALE_SIGNATURE"),
                AgentAssistantBlock.Text(text = "读取中"),
                AgentAssistantBlock.ToolCall(id = "toolu_old", name = "device_info", argumentsJson = "{}"),
            ),
            stopReason = AssistantStopReason.TOOL_USE,
            rawStopReason = "tool_use",
            replayState = ProviderReplayState.AnthropicSignedTurn(),
        )
        messages += assistant
        messages += AgentMessage.ToolResult(toolCallId = "toolu_old", content = "完成")
        messages += AgentMessage.assistant(content = "查询完成")
        messages += AgentMessage.userText("新的问题")

        val compacted = AgentContextCompactor(
            config,
            provider { _, _ -> response("此前任务已完成。") },
            AgentRunController(),
        ).compact(messages, 1, emptySet())

        assertFalse(compacted.toString().contains("STALE_SIGNATURE"))
        assertTrue(compacted.toString().contains("新的问题"))
        assertFalse(compacted.toString().contains("toolu_old"))
    }

    @Test
    fun overflowClassificationDoesNotTreatEveryBadRequestAsCapacityFailure() {
        assertEquals(
            "CONTEXT_OVERFLOW",
            AgentModelFailure.http(
                400,
                """{"error":{"code":"context_length_exceeded","message":"private fixture"}}""",
            ).code,
        )
        assertEquals(
            "CONTEXT_OVERFLOW",
            AgentModelFailure.http(
                400,
                """{"error":{"type":"invalid_request_error","message":"prompt is too long: fixture"}}""",
            ).code,
        )
        assertEquals(
            "HTTP_400",
            AgentModelFailure.http(
                400,
                """{"error":{"message":"invalid tool parameter"}}""",
            ).code,
        )
    }

    @Test
    fun explicitOverflowFailsWithoutCompactionOrReplay() {
        var normalRequests = 0
        var summaryRequests = 0
        val failure = assertThrows(AgentModelExecutionException::class.java) {
            AgentModelClient.complete(
                config,
                "继续",
                AgentModelClient.ToolExecutor { error("不应执行工具") },
                history = history(),
                provider = provider { request, emit ->
                    if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                        summaryRequests++
                        response("之前的任务已完成。")
                    } else if (normalRequests++ == 0) {
                        emit(ProviderEvent.BlockDelta(AssistantBlockKind.THINKING, 0, "失败思考"))
                        throw AgentModelFailure("CONTEXT_OVERFLOW", false, "fixture")
                    } else {
                        response("完成")
                    }
                },
            )
        }
        assertEquals("CONTEXT_OVERFLOW", (failure.cause as AgentModelFailure).code)
        assertEquals(1, normalRequests)
        assertEquals(0, summaryRequests)
        assertTrue(failure.transcript.isEmpty())
    }

    @Test
    fun hostedToolOverflowDoesNotReplayOrStartCompaction() {
        var requests = 0
        val error = assertThrows(AgentModelExecutionException::class.java) {
            AgentModelClient.complete(
                config,
                "查询",
                AgentModelClient.ToolExecutor { error("不应执行工具") },
                history = history(),
                provider = provider { _, emit ->
                    requests++
                    emit(ProviderEvent.HostedToolStarted("hosted", "web_search"))
                    throw AgentModelFailure("CONTEXT_OVERFLOW", false, "fixture")
                },
            )
        }
        assertEquals(1, requests)
        assertFalse((error.cause as AgentModelFailure).retryable)
    }

    @Test
    fun summaryRequestIncludesAllCompletedHistoryInOneRequest() {
        var requests = 0
        val seen = mutableListOf<String>()
        val result = AgentContextCompactor(
            config,
            provider { request, _ ->
                requests++
                val historyText = (request.messages[1] as AgentMessage.User).plainText()
                seen += historyText
                response("之前的工作已完成。")
            },
            AgentRunController(),
        ).compact(typedHistory(), 1, emptySet())
        assertEquals(1, requests)
        for (turn in 1..4) assertTrue(seen.any { it.contains("问题 $turn") })
        assertTrue(result.toString().contains("问题 6"))
    }

    @Test
    fun completedAnswerRemainsSuccessfulWhenFinalCompactionFails() {
        val events = mutableListOf<AgentEvent>()
        val finalText = "完整结果".repeat(17_000)
        val result = AgentModelClient.complete(
            config.copy(contextWindow = 80_000),
            "继续",
            AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history(),
            provider = provider { request, emit ->
                if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                    response("不完整", "length")
                } else {
                    emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 70_000)))
                    response(finalText)
                }
            },
            onEvent = events::add,
        )
        assertEquals(finalText, result.content)
        assertTrue(events.filterIsInstance<AgentEvent.ContextCompaction>().any { it.phase == "failed" })
        assertNotNull(result.contextSnapshot)
        assertEquals(finalText, result.contextSnapshot!!.messages.last().content)
        assertEquals(finalText, result.transcript.last().content)
    }

    @Test
    fun compactionReusesMainPrefixToolsAndSessionIdWithoutLeakingObservationsOrScreenContext() {
        val history = (1..4).flatMap { turn ->
            listOf(
                AgentModelClient.ConversationMessage("user", "历史任务 $turn"),
                AgentModelClient.ConversationMessage("assistant", "历史响应 $turn ".repeat(1500)),
            )
        }
        val events = mutableListOf<AgentEvent>()
        val capturedRequests = mutableListOf<ProviderRequest>()
        var round = 0
        val provider = provider { request, emit ->
            capturedRequests += ProviderRequest(
                config = request.config,
                messages = request.messages.toList(),
                tools = request.tools.toList(),
                sessionId = request.sessionId,
                purpose = request.purpose,
            )
            if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                emit(
                    ProviderEvent.Usage(
                        AgentTokenUsage(
                            contextTokens = 45_500,
                            inputTokens = 45_500,
                            outputTokens = 180,
                            cachedTokens = 44_000,
                            cacheWriteTokens = 300,
                        ),
                    ),
                )
                response("已归档此前历史与工具结果。\n关键实体与线索：get_current_context")
            } else if (round++ == 0) {
                emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 45_000, cachedTokens = 40_000)))
                ProviderResponse(
                    AgentMessage.assistant(
                        toolCalls = listOf(AgentModelClient.ToolCall("call-1", "get_current_context", "{}")),
                        stopReason = AssistantStopReason.TOOL_USE,
                        rawStopReason = "tool_calls",
                    ),
                )
            } else {
                emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 4_000, cachedTokens = 2_000)))
                response("全部完成")
            }
        }
        val result = AgentModelClient.complete(
            config = config.copy(contextWindow = 50_000),
            prompt = "当前问题",
            toolExecutor = AgentModelClient.ToolExecutor {
                AgentModelClient.ToolResult(
                    content = """{"ok":true}""",
                    images = listOf(
                        AgentModelClient.ModelImage("data:image/png;base64,PRIVATE_OBS_IMAGE", "image/png", 16),
                    ),
                )
            },
            history = history,
            provider = provider,
            sessionId = "stable-conv-session",
            assistantScreenContext = "PRIVATE_AUTOMATIC_SCREEN_CONTENT",
            onEvent = events::add,
        )

        assertEquals("全部完成", result.content)
        val mainRound1 = capturedRequests.first { it.purpose == ProviderRequestPurpose.CHAT }
        val compactionReq = capturedRequests.first { it.purpose == ProviderRequestPurpose.COMPACTION }
        assertEquals("stable-conv-session", compactionReq.sessionId)
        // 注：fork 的敏感工具名单含 get_current_context，折叠段含敏感调用时
        // 缓存复用被禁用（mainPrefixMessages=null），摘要走无工具隔离路径。
        // 这里断言的是「隔离路径也不得泄露观察图片/屏幕上下文」，而非工具目录相等。
        assertEquals(
            "折叠段含敏感调用时摘要请求应为无工具隔离路径",
            0,
            compactionReq.effectiveTools.size,
        )
        // 隔离路径用独立的摘要 system prompt（而非主请求的 persona 约束），
        // 故首条消息不相同；这里改为断言摘要请求确实带了自己的指令头。
        assertTrue(
            "隔离摘要请求应带摘要指令 system prompt",
            (compactionReq.messages.first() as AgentMessage.System)
                .content.contains("生成继续任务所需的上下文摘要"),
        )
        assertFalse(compactionReq.messages.toString().contains("PRIVATE_OBS_IMAGE"))
        assertFalse(compactionReq.messages.toString().contains("PRIVATE_AUTOMATIC_SCREEN_CONTENT"))
        // 隔离路径把被折叠历史渲染进摘要指令（而非复用主请求前缀），
        // 因此「历史任务 1」以文本形式出现；「当前问题」作为受保护用户回合保留。
        assertTrue(compactionReq.messages.toString().contains("历史任务 1"))
        // 受保护的当前用户回合不进摘要（摘要后原样保留），故不应出现在摘要请求里。
        assertFalse(
            "受保护的当前用户回合不应进摘要请求",
            compactionReq.messages.toString().contains("当前问题"),
        )
        // 隔离路径的最后一条是「待整理的历史」文本（origin=PROMPT）；
        // 缓存复用路径才是 COMPACTION_PROMPT。这里锁的是「最后一条必为用户消息」。
        assertTrue(
            "摘要请求最后一条必须是用户消息",
            compactionReq.messages.last() is AgentMessage.User,
        )
        val completedCompaction = events.filterIsInstance<AgentEvent.ContextCompaction>()
            .single { it.phase == AgentEvent.ContextCompaction.PHASE_COMPLETED }
        assertEquals("fold-1", completedCompaction.archiveId)
        assertEquals(45_500, completedCompaction.usage?.inputTokens)
        assertEquals(44_000, completedCompaction.usage?.cachedTokens)
        assertEquals(300, completedCompaction.usage?.cacheWriteTokens)
        assertEquals(AgentTokenUsage.REQUEST_KIND_COMPACTION, completedCompaction.usage?.requestKind)
        val snapshot = checkNotNull(result.contextSnapshot)
        val summaryMsg = snapshot.messages.first { it.contextSummary }
        assertEquals("fold-1", summaryMsg.compactionArchiveId)
        assertTrue(summaryMsg.content.contains("fold-1"))
        assertTrue(summaryMsg.content.contains(AgentConversationToolCatalog.READ_HISTORY))
    }

    @Test
    fun repeatedCompactionsIncrementArchiveIdAndFallBackIfModelAttemptsToolCall() {
        val firstMessages = typedHistory()
        val firstCompacted = AgentContextCompactor(
            config = config,
            provider = provider { _, _ -> response("第一段摘要。") },
            controller = AgentRunController(),
            mainTools = AgentToolDefinition.fromJsonArray(
                AgentToolCatalog.build(terminalTools = false, browserTools = false),
            ),
            mainSessionId = "s1",
            enableCacheReuse = true,
        ).compactWithOutcome(firstMessages, 1, emptySet())
        assertEquals("fold-1", firstCompacted.archiveId)

        val secondMessages = firstCompacted.messages.toMutableList().apply {
            add(AgentMessage.userText("新一轮任务"))
            add(AgentMessage.assistant(content = "后续结果 ".repeat(1500)))
        }
        var attempts = 0
        val secondCompacted = AgentContextCompactor(
            config = config,
            provider = provider { request, emit ->
                attempts++
                if (attempts == 1) {
                    assertTrue(request.tools.isNotEmpty())
                    emit(ProviderEvent.BlockStart(AssistantBlockKind.TOOL_CALL, 0, "c1", "get_current_context"))
                    response("")
                } else {
                    assertEquals(0, request.tools.size)
                    response("合并后的第二段摘要。")
                }
            },
            controller = AgentRunController(),
            mainTools = AgentToolDefinition.fromJsonArray(
                AgentToolCatalog.build(terminalTools = false, browserTools = false),
            ),
            mainSessionId = "s1",
            enableCacheReuse = true,
        ).compactWithOutcome(secondMessages, 1, emptySet())
        assertEquals(2, attempts)
        assertEquals("fold-2", secondCompacted.archiveId)
        assertTrue(secondCompacted.messages.toString().contains("fold-2"))
    }

    @Test
    fun manualCompactionIncludesConversationHistoryInRunToolsMatchingChat() {
        assertTrue(AgentRuntimeRunExecutor.supportsHistoryTool(AgentRuntimeWire.OP_CHAT))
        assertTrue(AgentRuntimeRunExecutor.supportsHistoryTool(AgentRuntimeWire.OP_COMPACT))
        assertFalse(AgentRuntimeRunExecutor.supportsHistoryTool(AgentRuntimeWire.OP_REWRITE_REPLY))

        val chatAdditionalTools = AgentRuntimeRunExecutor.buildRunTools(
            mcpTools = JSONArray(),
            subagentAllowed = true,
            includeHistoryTool = AgentRuntimeRunExecutor.supportsHistoryTool(AgentRuntimeWire.OP_CHAT),
            includeCharacterMemoryTools = false,
        )
        val compactAdditionalTools = AgentRuntimeRunExecutor.buildRunTools(
            mcpTools = JSONArray(),
            subagentAllowed = true,
            includeHistoryTool = AgentRuntimeRunExecutor.supportsHistoryTool(AgentRuntimeWire.OP_COMPACT),
            includeCharacterMemoryTools = false,
        )
        assertEquals(chatAdditionalTools.toString(), compactAdditionalTools.toString())

        val capturedRequests = mutableListOf<ProviderRequest>()
        val recordingProvider = provider { request, _ ->
            capturedRequests += request
            response("已完成。")
        }

        AgentModelClient.complete(
            config = config,
            prompt = "继续",
            toolExecutor = AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history(),
            provider = recordingProvider,
            sessionId = "manual-compact-session",
            additionalTools = chatAdditionalTools,
        )
        AgentModelClient.complete(
            config = config,
            prompt = "",
            toolExecutor = AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history(),
            provider = recordingProvider,
            sessionId = "manual-compact-session",
            compactOnly = true,
            additionalTools = compactAdditionalTools,
        )

        val chatRequest = capturedRequests.first { it.purpose == ProviderRequestPurpose.CHAT }
        val compactRequest = capturedRequests.first { it.purpose == ProviderRequestPurpose.COMPACTION }
        val compactToolNames = compactRequest.effectiveTools.map { it.name }
        assertTrue(AgentConversationToolCatalog.READ_HISTORY in compactToolNames)
        assertEquals(chatRequest.effectiveTools, compactRequest.effectiveTools)
    }

    private fun history() = (1..6).flatMap { turn ->
        listOf(
            AgentModelClient.ConversationMessage("user", "问题 $turn"),
            AgentModelClient.ConversationMessage("assistant", "事实 ".repeat(1000)),
        )
    }

    private fun typedHistory(): MutableList<AgentMessage> = buildList {
        add(AgentMessage.system("固定规则"))
        addAll(history().mapNotNull(AgentConversationCodec::toAgentMessage))
    }.toMutableList()

    private fun jsonHistory(): MutableList<AgentMessage> = typedHistory()

    private fun sensitiveMemoryHistory(
        secretArg: String,
        secretResult: String,
        id: String = "call-s",
    ): MutableList<AgentMessage> {
        val messages = jsonHistory()
        messages.add(
            AgentMessage.assistant(
                toolCalls = listOf(
                    AgentModelClient.ToolCall(
                        id = id,
                        name = "memory_write",
                        argumentsJson =
                            """{"mode":"append","revision":"${"a".repeat(64)}","content":"$secretArg"}""",
                    ),
                ),
            ),
        )
        messages.add(
            AgentMessage.ToolResult(
                toolCallId = id,
                content = """{"ok":true,"note":"$secretResult"}""",
            ),
        )
        messages.add(AgentMessage.userText("最新问题"))
        return messages
    }

    private fun response(text: String, stop: String = "stop") = ProviderResponse(
        AgentMessage.assistant(
            content = text,
            stopReason = AssistantStopReason.fromWireValue(stop),
            rawStopReason = stop,
        ),
    )

    private fun provider(block: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse) = object : AgentProviderClient {
        override val id = "fixture"
        override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, toolResultImages = true)
        override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse =
            block(request, onEvent)
    }

@Test
    fun cacheReuseStillWorksWithoutSensitiveCalls() {
        // 无敏感调用时缓存复用分支保持原行为（前缀投影不被误杀）。
        val messages = jsonHistory()
        messages.add(AgentMessage.userText("最新问题"))
        var sawRequest = false
        AgentContextCompactor(config, provider { request, _ ->
            sawRequest = true
            assertTrue("缓存复用分支应保留历史前缀", request.messages.size >= 3)
            response("摘要完成。")
        }, AgentRunController(), enableCacheReuse = true).compact(messages, 1, emptySet())
        assertTrue(sawRequest)
    }

@Test
    fun dynamicallySensitiveSetDeviceStateIsCompactedSafely() {
        // set_device_state 不在 AgentSensitiveToolPolicy 名单，靠 sensitiveIds 动态标记；
        // 折叠段内出现时同样禁用缓存复用并安全投影。
        val messages = jsonHistory()
        messages.add(
            AgentMessage.assistant(
                toolCalls = listOf(
                    AgentModelClient.ToolCall(
                        id = "call-dev",
                        name = "set_device_state",
                        argumentsJson = """{"target":"location","enabled":true}""",
                    ),
                ),
            ),
        )
        messages.add(
            AgentMessage.ToolResult(
                toolCallId = "call-dev",
                content = """{"ok":true,"detail":"SECRET_DEV_RESULT"}""",
            ),
        )
        messages.add(AgentMessage.userText("最新问题"))
        val compacted = AgentContextCompactor(config, provider { request, _ ->
            val body = request.messages.toString()
            assertFalse("动态敏感工具的原始参数不得进摘要请求", body.contains("location"))
            assertFalse("动态敏感工具的原始结果不得进摘要请求", body.contains("SECRET_DEV_RESULT"))
            response("摘要完成。")
        }, AgentRunController(), enableCacheReuse = true).compact(messages, 1, setOf("call-dev"))
        val persisted = AgentConversationCodec.encodeTranscriptForStorage(
            AgentConversationCodec.transcript(compacted, 1),
        )
        assertFalse(persisted.contains("SECRET_DEV_RESULT"))
    }

@Test
    fun placeholderOnlySensitiveCallsDisableCacheReuse() {
        // 纵深防御：即使已脱敏占位调用绕过 prune 进入 messages（sensitiveIds 空、名单外），
        // hasSensitiveCalls 也必须靠占位识别禁用缓存复用，摘要请求不得出现其骨架。
        val messages = jsonHistory()
        messages.add(
            AgentMessage.assistant(
                toolCalls = listOf(
                    AgentModelClient.ToolCall(
                        id = "call-x",
                        name = "set_device_state",
                        argumentsJson = AgentConversationCodec.REDACTED_ARGUMENTS_PLACEHOLDER,
                    ),
                ),
            ),
        )
        messages.add(
            AgentMessage.ToolResult(
                toolCallId = "call-x",
                content = "[敏感工具参数与原始结果仅供当前回合使用，未写入持久会话]",
            ),
        )
        messages.add(AgentMessage.userText("最新问题"))
        var sawRequest = false
        AgentContextCompactor(config, provider { request, _ ->
            sawRequest = true
            val body = request.messages.toString()
            assertFalse("占位调用骨架不得进摘要请求: $body", body.contains("set_device_state"))
            response("摘要完成。")
        }, AgentRunController(), enableCacheReuse = true).compact(messages, 1, emptySet())
        assertTrue(sawRequest)
    }

@Test
    fun sensitiveCallsAreSafeWithCacheReuseDisabled() {
        val messages = sensitiveMemoryHistory("SECRET_ARG", "SECRET_RESULT")
        val compacted = AgentContextCompactor(config, provider { request, _ ->
            val body = request.messages.toString()
            assertFalse(body.contains("SECRET_ARG"))
            assertFalse(body.contains("SECRET_RESULT"))
            response("摘要完成。")
        }, AgentRunController(), enableCacheReuse = false).compact(messages, 1, setOf("call-s"))
        val persisted = AgentConversationCodec.encodeTranscriptForStorage(
            AgentConversationCodec.transcript(compacted, 1),
        )
        assertFalse(persisted.contains("SECRET_ARG"))
        assertFalse(persisted.contains("SECRET_RESULT"))
    }

@Test
    fun sensitiveCallsDisableCacheReuseAndNeverReachCompactionInput() {
        // enableCacheReuse=true（AgentLoop 默认）+ 折叠段含敏感调用：缓存复用分支必须禁用，
        // 原始参数/结果不得进入摘要请求，也不得进入持久化摘要。自动压缩与手动压缩
        // 共用 compactWithOutcome 入口，此处覆盖两者共通的安全投影。
        val messages = sensitiveMemoryHistory("SECRET_ARG", "SECRET_RESULT")
        val compacted = AgentContextCompactor(config, provider { request, _ ->
            val body = request.messages.toString()
            assertFalse("原始敏感参数不得进摘要请求", body.contains("SECRET_ARG"))
            assertFalse("原始敏感结果不得进摘要请求", body.contains("SECRET_RESULT"))
            response("摘要完成。")
        }, AgentRunController(), enableCacheReuse = true).compact(messages, 1, setOf("call-s"))
        val persisted = AgentConversationCodec.encodeTranscriptForStorage(
            AgentConversationCodec.transcript(compacted, 1),
        )
        assertFalse("原始敏感参数不得进持久化摘要", persisted.contains("SECRET_ARG"))
        assertFalse("原始敏感结果不得进持久化摘要", persisted.contains("SECRET_RESULT"))
    }
}
