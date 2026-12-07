package io.github.mangi.eta.agent.model

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.roleplay.RoleplayRunContext
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import io.github.mangi.eta.agent.subagent.SubagentActivitySnapshot
import io.github.mangi.eta.core.AppStrings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.json.JSONObject
import io.github.mangi.eta.agent.model.format.AgentTraceFormatter
import io.github.mangi.eta.agent.model.format.CitationFormatter
import io.github.mangi.eta.agent.model.format.CitationSource
import io.github.mangi.eta.agent.media.ModelImageBudget
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentModelRetry
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.AssistantBlockKind
import io.github.mangi.eta.agent.model.provider.AssistantStopReason
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.model.provider.providerMessageText
import io.github.mangi.eta.core.AndroidAgentLogger

/**
 * 单次 Agent run 的纯编排循环。
 *
 * 一次 assistant 响应及其完整工具批次构成一个 turn；
 * steering 只在 turn 结束后注入，不能用取消网络或关闭工具资源来模拟。循环不设置本地轮次上限，
 * 由模型自然结束、取消或错误终止。
 */
internal class AgentLoop(
    private val config: AgentModelClient.ModelConfig,
    private val messages: MutableList<AgentMessage>,
    private val tools: List<AgentToolDefinition>,
    private val provider: AgentProviderClient,
    private val toolExecutor: AgentModelClient.ToolExecutor,
    private val runController: AgentRunController,
    private val traceFormatter: AgentTraceFormatter,
    private val onEvent: (AgentEvent) -> Unit,
    private val toolsForRound: (() -> List<AgentToolDefinition>)? = null,
    private val modelRetry: AgentModelRetry = AgentModelRetry(),
    private val sessionId: String = java.util.UUID.randomUUID().toString(),
    private val transcript: MutableList<AgentMessage> = mutableListOf(),
    private val systemCount: Int = 0,
    private val operationId: String = sessionId,
    private val onContextSnapshot: (AgentContextSnapshot) -> Unit = {},
    private val onTranscript: (List<AgentModelClient.ConversationMessage>) -> Unit = {},
    private val purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT,
    private val roleplayContext: RoleplayRunContext? = null,
    initialSupplementIndex: Int = 0,
    private val maxRounds: Int? = null,
    private val repeatToolBreakerEnabled: Boolean = false,
    subagentsDigestProvider: (() -> String)? = null,
) {
    data class Result(
        val content: String,
        val reasoningContent: String,
        val sensitiveToolCallIds: Set<String>,
        val stopReason: String = SubagentActivitySnapshot.STOP_COMPLETED,
        val sources: List<CitationSource> = emptyList(),
    )

    private data class ToolOutcome(
        val call: AgentModelClient.ToolCall,
        val result: AgentModelClient.ToolResult,
    )

    private var availableToolNames = emptySet<String>()
    private val accumulatedReasoning = StringBuilder()
    private val thinkingBlockStartMs = mutableMapOf<Pair<Int, Int>, Long>()
    private val sensitiveToolCallIds = linkedSetOf<String>()
    private val toolBatchLock = Any()
    private var pendingToolImageMessage: AgentMessage.User? = null
    private var pendingToolResultImages = emptyMap<String, List<AgentModelClient.ModelImage>>()
    private val turnMetrics = TurnMetricsAccumulator()
    private val fetchedWebSources = mutableListOf<CitationSource>()
    private val searchedWebSources = mutableListOf<CitationSource>()
    private val retainedTurnSources = mutableListOf<CitationSource>()
    private var precedingTools: List<AgentToolDefinition>? = null
    @Volatile
    private var lastBalancedMessageEnd: Int = messages.size

    /**
     * 重复调用检测：连续用**完全相同的参数**调同一个工具，通常意味着模型在原地打转
     * （改了没生效、看错了输出、或忘了已经试过）。
     *
     * 只提醒、不拦截：有些工具确实需要幂等重试（等页面加载完再点），硬阻断会误伤。
     */
    private var lastToolSignature: String? = null
    private var repeatToolStreak = 0
    private var pendingRepeatNudge: String? = null

    /**
     * 空回合纠偏计数：模型只产出思考、既没有正文也没有工具调用时，本回合等于什么都没做。
     *
     * 出现工具进展即复位——跨越正常回合累计会把「偶发空回合」误判成顽固故障。
     */
    private var emptyRoundStreak = 0
    private var autoContinueRounds = 0
    private var pendingEmptyRoundNudge: String? = null
    private val context = AgentContextSession(
        config, messages, systemCount, operationId, provider, runController,
        { sensitiveToolCallIds }, onEvent, onContextSnapshot, { transcript.size },
        roleplay = roleplayContext != null,
        mainToolsProvider = { precedingTools ?: tools },
        mainSessionId = sessionId,
        messageProjector = { source -> roleplayContext?.projectMessages(source) ?: source },
        enableCacheReuse = true,
        subagentsDigestProvider = subagentsDigestProvider,
    )
    private var supplementIndex = initialSupplementIndex

    fun contextSnapshot(): AgentContextSnapshot? = context.snapshot()

    /**
     * 供当前轮次内的 `fork=true` 子分身截取截至本轮 assistant 调用前的完整闭合历史，
     * 严格剔除瞬态观察截图与未闭合工具调用，保持与主请求一致的前缀缓存序列。
     */
    fun completedHistoryForFork(): List<AgentModelClient.ConversationMessage> = synchronized(toolBatchLock) {
        val safeEnd = lastBalancedMessageEnd.coerceIn(systemCount, messages.size)
        if (safeEnd <= systemCount) return emptyList()
        val slice = messages.subList(systemCount, safeEnd)
            .filterNot { it is AgentMessage.User && it.isTransientObservation }
        AgentConversationCodec.transcript(slice, 0, sensitiveToolCallIds)
    }

    private fun appendMessage(message: AgentMessage) {
        messages.add(message)
        transcript.add(message)
    }

    /**
     * 运行中插话等持久消息必须落在瞬态工具观察截图之前，
     * 避免下轮摘除尾部截图时改变该消息的前缀位置并击穿提示缓存断点。
     */
    private fun appendMessageBeforePendingObservation(message: AgentMessage) {
        val pending = pendingToolImageMessage
        val observationIndex = if (pending != null) {
            messages.indexOfLast { it === pending }
        } else {
            -1
        }
        if (observationIndex >= 0) {
            messages.add(observationIndex, message)
        } else {
            messages.add(message)
        }
        transcript.add(message)
    }

    private var publishedTranscriptSize = 0

    private fun publishTranscript() {
        if (publishedTranscriptSize == transcript.size) return
        onTranscript(AgentConversationCodec.transcript(transcript, 0, sensitiveToolCallIds))
        publishedTranscriptSize = transcript.size
    }

    fun compactOnly(): Result {
        context.compact(force = true)
        return Result("", "", emptySet())
    }

    fun reasoningSnapshot(): String = accumulatedReasoning.toString().trim()

    fun sensitiveToolCallIdsSnapshot(): Set<String> = sensitiveToolCallIds.toSet()

    fun run(): Result {
        var round = 1
        var forcedWrapUpReason: String? = null
        var lastToolBatchSignature: String? = null
        var consecutiveIdenticalBatches = 0

        while (true) {
            runController.throwIfCancelled()
            if (purpose.allowsTools && forcedWrapUpReason == null) appendPendingSteeringMessage()

            // 带签名的工具链沿用发出调用时的请求前缀，工具链完成后再刷新目录。
            val roundTools = if (SignedToolContext.hasPendingResponse(messages)) {
                precedingTools ?: tools
            } else if (purpose.allowsTools) {
                toolsForRound?.invoke() ?: tools
            } else {
                emptyList()
            }
            precedingTools = roundTools
            availableToolNames = roundTools.mapTo(mutableSetOf()) { it.name }
            publishTranscript()
            if (purpose.allowsTools) context.compact()
            synchronized(toolBatchLock) {
                lastBalancedMessageEnd = messages.size
            }
            var requestMessages = AssistantScreenContextProjection.project(
                roleplayContext?.projectMessages(messages) ?: messages.toList(),
            )
            // 重复调用提醒只随下一轮请求发出，不写回持久历史。
            pendingRepeatNudge?.let { nudge ->
                pendingRepeatNudge = null
                requestMessages = requestMessages + AgentMessage.user(
                    text = nudge,
                    origin = AgentUserTurnOrigin.NUDGE,
                )
            }
            // 空回合纠偏同样只随下一轮请求发出，不写回持久历史。
            pendingEmptyRoundNudge?.let { nudge ->
                pendingEmptyRoundNudge = null
                requestMessages = JSONArray().also { merged ->
                    for (index in 0 until requestMessages.length()) merged.put(requestMessages.get(index))
                    merged.put(AgentConversationCodec.userTextMessage(nudge).put("_eta_nudge", true))
                }
            }
            var roundInputTokens: Int? = null
            var roundUsage: AgentTokenUsage? = null
            var stepStartedAtMs = monotonicNowMs()
            var firstTokenAtMs: Long? = null
            var lastTextBlockIndex: Int? = null
            var lastTextBlockChars = 0
            val reasoningLengthBeforeRound = accumulatedReasoning.length
            val completedRound = try {
                modelRetry.complete(
                    initialRound = round,
                    request = ProviderRequest(config, requestMessages, roundTools, sessionId, purpose, pendingToolResultImages),
                    provider = provider,
                    controller = runController,
                    onEvent = { event ->
                        if (event is AgentEvent.RoundStarted) {
                            roundInputTokens = null
                            roundUsage = null
                            stepStartedAtMs = monotonicNowMs()
                            firstTokenAtMs = null
                            lastTextBlockIndex = null
                            lastTextBlockChars = 0
                        }
                        onEvent(event)
                    },
                    onProviderEvent = { attemptRound, providerEvent ->
                        if (!purpose.allowsTools && (providerEvent is ProviderEvent.HostedToolStarted ||
                                providerEvent is ProviderEvent.BlockStart && providerEvent.kind == AssistantBlockKind.TOOL_CALL)) {
                            throw AgentModelFailure(
                                "REPLY_REWRITE_TOOL_CALL",
                                false,
                                AppStrings.get(
                                    R.string.loop_err_reply_rewrite_tool_call,
                                    "改写回复时模型请求了工具，已停止；原回复未改变。",
                                ),
                            )
                        }
                        if (providerEvent is ProviderEvent.RequestStarted) {
                            stepStartedAtMs = monotonicNowMs()
                            firstTokenAtMs = null
                        }
                        if (firstTokenAtMs == null &&
                            providerEvent is ProviderEvent.BlockDelta &&
                            providerEvent.delta.isNotEmpty()
                        ) {
                            firstTokenAtMs = monotonicNowMs()
                        }
                        if (providerEvent is ProviderEvent.Usage) {
                            roundUsage = providerEvent.usage
                            roundInputTokens = providerEvent.contextInputTokens ?: roundInputTokens
                        }
                        if (providerEvent is ProviderEvent.BlockStart &&
                            providerEvent.kind == AssistantBlockKind.THINKING
                        ) {
                            thinkingBlockStartMs[attemptRound to providerEvent.index] = monotonicNowMs()
                        }
                        if (providerEvent is ProviderEvent.BlockDelta &&
                            providerEvent.kind == AssistantBlockKind.THINKING
                        ) {
                            thinkingBlockStartMs.putIfAbsent(attemptRound to providerEvent.index, monotonicNowMs())
                            accumulatedReasoning.append(providerEvent.delta)
                        }
                        if (providerEvent is ProviderEvent.BlockDelta &&
                            providerEvent.kind == AssistantBlockKind.TEXT
                        ) {
                            if (lastTextBlockIndex != providerEvent.index) {
                                lastTextBlockIndex = providerEvent.index
                                lastTextBlockChars = 0
                            }
                            lastTextBlockChars += providerEvent.delta.length
                        }
                        if (providerEvent is ProviderEvent.BlockEnd &&
                            providerEvent.kind == AssistantBlockKind.TEXT
                        ) {
                            lastTextBlockIndex = providerEvent.index
                            lastTextBlockChars = providerEvent.content.length
                        }
                        if (providerEvent !is ProviderEvent.Usage) {
                            providerEvent.toAgentEvent(attemptRound)?.let(onEvent)
                        }
                    },
                    discardAttemptReasoning = { accumulatedReasoning.setLength(reasoningLengthBeforeRound) },
                ).also { response ->
                    rejectContentFilter(response.response)
                    if (purpose == ProviderRequestPurpose.CHAT) validateChatResponse(response.response)
                }
            } finally {
                // 同一回合的重试仍需原始观察；整个回合结束后才移除截图。
                clearPendingToolImages()
            }
            val completedAtMs = monotonicNowMs()
            val stepLlmMs = (completedAtMs - stepStartedAtMs).coerceAtLeast(0L)
            val stepTtftMs = firstTokenAtMs?.let { (it - stepStartedAtMs).coerceAtLeast(0L) }
            val stepDecodeMs = firstTokenAtMs?.let { (completedAtMs - it).coerceAtLeast(0L) }
            context.observeInputTokens(roundInputTokens)
            round = completedRound.round
            val providerResponse = completedRound.response

            runController.throwIfCancelled()
            val assistantMessage = providerResponse.assistantMessage.withNormalizedToolCalls()
            val toolCalls = assistantMessage.toolCalls
            if (!purpose.allowsTools && toolCalls.isNotEmpty()) {
                throw AgentModelFailure(
                    "REPLY_REWRITE_TOOL_CALL",
                    false,
                    AppStrings.get(
                        R.string.loop_err_reply_rewrite_tool_call,
                        "改写回复时模型请求了工具，已停止；原回复未改变。",
                    ),
                )
            }
            if (purpose == ProviderRequestPurpose.REPLY_REWRITE && providerResponse.stopReason != AssistantStopReason.END_TURN) {
                throw AgentModelFailure(
                    "REPLY_REWRITE_INCOMPLETE",
                    false,
                    AppStrings.get(
                        R.string.loop_err_reply_rewrite_incomplete,
                        "模型未返回完整的改写回复；原回复未改变。",
                    ),
                )
            }
            val assistantReasoning = assistantMessage.reasoningContent
            if (
                assistantReasoning.isNotBlank() &&
                accumulatedReasoning.length == reasoningLengthBeforeRound
            ) {
                accumulatedReasoning.append(assistantReasoning)
            }

            synchronized(toolBatchLock) {
                lastBalancedMessageEnd = messages.size
            }
            appendMessage(assistantMessage.copy(messageId = "assistant-$operationId-$round"))
            onEvent(
                AgentEvent.AssistantReceived(
                    round = round,
                    contentChars = assistantMessage.textContent.length,
                    reasoningContent = assistantReasoning,
                    toolNames = toolCalls.map { it.name },
                )
            )
            val accumulatedUsage = turnMetrics.recordStep(
                stepLlmMs = stepLlmMs,
                stepTtftMs = stepTtftMs,
                stepDecodeMs = stepDecodeMs,
                stepUsage = roundUsage,
                stepPromptTokens = roundInputTokens,
            )
            if (!accumulatedUsage.isEmpty) {
                onEvent(AgentEvent.UsageReceived(round = round, usage = accumulatedUsage))
            }

            if (toolCalls.isNotEmpty()) {
                if (forcedWrapUpReason != null) {
                    // 收尾回合保持工具 Schema 不变以保护缓存前缀；若模型仍请求工具，补齐拒绝配对并直接收束。
                    toolCalls.forEach { call ->
                        val rejected = rejectedToolOutcome(
                            round = round,
                            toolCall = call,
                            code = "STEP_BUDGET_EXHAUSTED",
                            message = "已进入收尾阶段，本次工具未执行",
                        )
                        appendMessage(AgentMessage.toolResult(rejected.call, rejected.result))
                    }
                    publishTranscript()
                    val fallbackText = assistantMessage.textContent.trim().takeIf { it.isNotBlank() && it != "null" }
                        ?: "已达到单次执行预算（$forcedWrapUpReason），请结合已完成的工具步骤或通过 resume 继续推进。"
                    val mergedSources = CitationFormatter.merge(retainedTurnSources + fetchedWebSources, searchedWebSources)
                    onEvent(AgentEvent.RunFinished(round = round, contentChars = fallbackText.length))
                    return Result(
                        content = fallbackText,
                        reasoningContent = reasoningSnapshot(),
                        sensitiveToolCallIds = sensitiveToolCallIds.toSet(),
                        stopReason = forcedWrapUpReason,
                        sources = mergedSources,
                    )
                }

                // 工具跑出了实际进展：空回合计数复位，避免跨越正常回合累计。
                emptyRoundStreak = 0
                autoContinueRounds = 0
                val outcomes = executeToolBatch(round, toolCalls, providerResponse.stopReason)
                // 方案 A：用量元信息只挂在「最后一个非 memory_get 的工具结果」末尾，一次性写入。
                // memory_get 刚做过 L0 豁免以完整返回，不能被元信息污染。
                // tool_result 进入 messages 后不再改动 → 前缀稳定，对 DeepSeek/OpenAI 前缀匹配与
                // Anthropic cache_control 断点前移均安全（已发送内容不变是所有前缀缓存的共同前提）。
                val usageGauge = context.usageGauge()
                val usageTargetIndex = outcomes.indexOfLast { it.call.name !in MEMORY_READ_RESULT_TOOLS }
                outcomes.forEachIndexed { index, outcome ->
                    collectLocalWebSources(outcome)
                    // L0 入口压缩：结果在进历史前就瘦身，不改写已有消息 → 前缀缓存零影响。
                    // 埋点：压缩发生时记录前后长度。没有它就无法证明这个功能实际触发过、省了多少。
                    val raw = outcome.result.content
                    val exempt = outcome.call.name in MEMORY_READ_RESULT_TOOLS
                    val compacted = if (exempt) raw else AgentToolOutputCompactor.compact(raw)
                    if (compacted.length != raw.length) {
                        AndroidAgentLogger.info(
                            "l0_compact tool=${outcome.call.name} ${raw.length}->${compacted.length}",
                        )
                    } else if (!exempt && raw.length > AgentToolOutputCompactor.SOFT_LIMIT_CHARS) {
                        // 超过文本阈值却原样放行 = 走了结构化通道。
                        // 没有这条埋点，日志里「没有 l0_compact」既可能是「阈值够用」也可能是
                        // 「这次刚好没超」，装机后无从判断 32K 这个阈值到底够不够。
                        // 豁免工具（memory_get）不算结构化放行，单独排除，否则这条日志会污染验收判断。
                        // 与 l0_compact 同级用 info：JVM 单测里 android.util.Log.d 未 mock 会抛异常，
                        // debug 级别会让 AgentLoop 的调用方直接失败。
                        AndroidAgentLogger.info(
                            "l0_pass tool=${outcome.call.name} len=${raw.length}",
                        )
                    }
                    val finalContent = if (index == usageTargetIndex && usageGauge != null) {
                        compacted + "\n\n" + usageGauge
                    } else {
                        compacted
                    }
                    appendMessage(
                        AgentMessage.toolResult(outcome.call, outcome.result.copy(content = finalContent)),
                    )
                }
                publishTranscript()
                appendToolImages(round, outcomes)

                if (repeatToolBreakerEnabled) {
                    val signature = toolBatchSignature(toolCalls)
                    if (signature == lastToolBatchSignature) {
                        consecutiveIdenticalBatches += 1
                    } else {
                        lastToolBatchSignature = signature
                        consecutiveIdenticalBatches = 1
                    }
                    if (consecutiveIdenticalBatches >= REPEAT_BREAKER_FORCE_WRAP_UP) {
                        forcedWrapUpReason = SubagentActivitySnapshot.STOP_REPEAT_BREAKER
                        appendMessageBeforePendingObservation(
                            wrapUpReminderMessage(
                                round = round,
                                text = "系统提醒：检测到连续 $consecutiveIdenticalBatches 轮发起完全相同的工具调用仍未推进任务，已触发防空转熔断。" +
                                    "下一轮严禁再调用任何工具，请立即用纯文本总结目前已确认的事实、阻塞原因与需要主 Agent 补充的条件。",
                            ),
                        )
                    } else if (consecutiveIdenticalBatches == REPEAT_BREAKER_WARN_AT) {
                        appendMessageBeforePendingObservation(
                            wrapUpReminderMessage(
                                round = round,
                                text = "系统提醒：你已连续 $consecutiveIdenticalBatches 轮使用相同的工具与参数。请勿原样重试；请检查错误原因、调整查询参数、换用其他可用工具，或直接总结已知结论。",
                            ),
                        )
                    }
                }

                val effectiveCap = maxRounds?.takeIf { it > 0 }
                if (forcedWrapUpReason == null && effectiveCap != null && round + 1 >= effectiveCap) {
                    forcedWrapUpReason = SubagentActivitySnapshot.STOP_MAX_STEPS
                    appendMessageBeforePendingObservation(
                        wrapUpReminderMessage(
                            round = round,
                            text = "系统提醒：即将到达当前子任务的单次步数预算上限（$effectiveCap 步）。" +
                                "下一轮严禁再调用任何工具，请立即基于目前已取得的全部证据输出完整的阶段性交接报告：1. 已核实结论与关键数据；2. 未完成部分；3. 建议主 Agent 后续采取的动作。",
                        ),
                    )
                }

                publishTranscript()
                round += 1
                continue
            }

            val turnSources = CitationFormatter.merge(fetchedWebSources, searchedWebSources)
            if (turnSources.isNotEmpty()) {
                retainedTurnSources += turnSources
            }
            if (lastTextBlockIndex != null && (fetchedWebSources.isNotEmpty() || searchedWebSources.isNotEmpty())) {
                if (turnSources.isNotEmpty()) {
                    onEvent(
                        AgentEvent.AssistantBlockEnd(
                            round = round,
                            kind = AgentEvent.AssistantBlockKind.TEXT,
                            index = lastTextBlockIndex!!,
                            contentChars = lastTextBlockChars,
                            sources = turnSources,
                        ),
                    )
                }
                fetchedWebSources.clear()
                searchedWebSources.clear()
            }

            publishTranscript()

            // assistant 已自然结束时再检查 steering。这样补充消息不会丢掉刚完成的回答。
            if (purpose.allowsTools && forcedWrapUpReason == null && appendPendingSteeringOrSeal()) {
                round += 1
                continue
            }

            val content = assistantMessage.textContent.trim()
            if (content.isBlank() || content == "null") {
                val finishReason = assistantMessage.rawStopReason
                val message = if (finishReason.isNotBlank()) {
                    AppStrings.get(
                        R.string.loop_err_empty_response_reason,
                        "模型接口第 %1\$d 轮返回为空：%2\$s",
                        round,
                        finishReason,
                    )
                } else {
                    AppStrings.get(
                        R.string.loop_err_empty_response,
                        "模型接口第 %1\$d 轮返回为空",
                        round,
                        )
                // 走到这里说明「只产生了思考、没有正文也没有工具调用」（validateChatResponse 已放行）。
                // 本回合没有任何产出：先纠偏重试；预算用尽后按「运行已完成但没有返回文字」收尾，
                // 而不是让整次运行失败、丢掉此前已完成的工具工作。
                emptyRoundStreak += 1
                if (emptyRoundStreak <= MAX_EMPTY_ROUND_NUDGES) {
                    pendingEmptyRoundNudge = EMPTY_ROUND_NUDGE
                    round += 1
                    continue
                }
                publishTranscript()
                // 静默返回空正文会让用户以为「点了没反应」；给一句解释，进度仍完整保留。
                onEvent(AgentEvent.RunFinished(round = round, contentChars = EMPTY_ROUND_FALLBACK.length))
                return Result(
                    content = EMPTY_ROUND_FALLBACK,
                    reasoningContent = reasoningSnapshot(),
                    sensitiveToolCallIds = sensitiveToolCallIds.toSet(),
                )
            }

            // 方案 C：收尾拦截——模型说了「下一步/要继续」却不再调工具（tools_json 为空即走到这里），
            // 而用户明确要求跑到底时，自动注入一条续跑指令再跑一轮，避免「承诺了却收工」。
            // 仅在用户要求跑到底时启用，且有连续自动续跑上限，防止任务真做完时无限空转。
            if (purpose.allowsTools && autoContinueRounds < MAX_AUTO_CONTINUE_ROUNDS &&
                isClosingWithoutAction(content) && userRequestedCompletion()
            ) {
                autoContinueRounds += 1
                AndroidAgentLogger.info("auto_continue round=$round n=$autoContinueRounds")
                appendMessageBeforePendingObservation(autoContinueMessage())
                context.userAppended()
                turnMetrics.reset()
                fetchedWebSources.clear()
                searchedWebSources.clear()
                round += 1
                continue
            }

            publishTranscript()
            if (purpose.allowsTools) context.compact(final = true)
            val allSources = CitationFormatter.merge(retainedTurnSources + fetchedWebSources, searchedWebSources)
            onEvent(AgentEvent.RunFinished(round = round, contentChars = content.length))
            return Result(
                content = content,
                reasoningContent = reasoningSnapshot(),
                sensitiveToolCallIds = sensitiveToolCallIds.toSet(),
                stopReason = forcedWrapUpReason ?: SubagentActivitySnapshot.STOP_COMPLETED,
                sources = allSources,
            )
        }
    }

    /**
     * 拒答或过滤会在流中途截断回复，半截正文、思考块和工具调用都不能进入上下文：
     * 带着被截断的签名块继续请求会被上游判定为改动了 thinking 块，同一会话随后每轮都会 400。
     * 因此不写入 history、不执行工具，直接结束本次运行，由用户改写请求或换模型。
     */
    private fun rejectContentFilter(response: ProviderResponse) {
        if (response.stopReason != AssistantStopReason.CONTENT_FILTER) return
        val explanation = response.assistantMessage.refusalExplanation
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        throw AgentModelFailure(
            "MODEL_CONTENT_FILTER",
            false,
            if (explanation != null) {
                AppStrings.get(
                    R.string.loop_err_content_filter_detail,
                    "模型服务商拦截了本次回复，未完成的内容已丢弃。服务商说明：%1\$s请修改或删除触发拦截的请求后重试，或换用其他模型。",
                    explanation,
                )
            } else {
                AppStrings.get(
                    R.string.loop_err_content_filter,
                    "模型服务商拦截了本次回复，未完成的内容已丢弃。请修改或删除触发拦截的请求后重试，或换用其他模型。",
                )
            },
        )
    }

    private fun validateChatResponse(response: ProviderResponse) {
        val message = response.assistantMessage
        if (message.toolCalls.isNotEmpty()) return
        val content = message.textContent.trim()
        if (content.isNotBlank() && content != "null") return
        // 只有「产生了思考却没有正文」的正常结束才走纠偏预算；纯空响应（无思考）保持上游语义，
        // 直接按 MODEL_EMPTY_RESPONSE 失败——给一个什么都没想的回合重试没有意义。
        if (response.stopReason == AssistantStopReason.END_TURN &&
            emptyRoundStreak <= MAX_EMPTY_ROUND_NUDGES &&
            message.optString("reasoning_content").isNotBlank()
        ) {
            return
        }
        throw when (response.stopReason) {
            AssistantStopReason.OUTPUT_LIMIT ->
                AgentModelFailure(
                    "MODEL_OUTPUT_LIMIT",
                    false,
                    AppStrings.get(
                        R.string.loop_err_output_limit,
                        "模型输出额度已耗尽但未生成正文，请检查输出上限或降低思考强度。",
                    ),
                )
            else -> AgentModelFailure(
                "MODEL_EMPTY_RESPONSE",
                false,
                AppStrings.get(
                    R.string.loop_err_empty_model_response,
                    "模型未返回正文或工具调用，请检查服务商状态。",
                ),
            )
        }
    }

    private fun appendPendingSteeringMessage(): Boolean {
        val supplement = runController.pollSteeringMessage() ?: return false
        appendMessageBeforePendingObservation(steeringMessage(supplement))
        context.userAppended()
        turnMetrics.reset()
        fetchedWebSources.clear()
        searchedWebSources.clear()
        return true
    }

    private fun appendPendingSteeringOrSeal(): Boolean {
        val supplement = runController.pollSteeringOrSeal() ?: return false
        appendMessageBeforePendingObservation(steeringMessage(supplement))
        context.userAppended()
        turnMetrics.reset()
        fetchedWebSources.clear()
        searchedWebSources.clear()
        return true
    }

    private fun collectLocalWebSources(outcome: ToolOutcome) {
        val name = outcome.call.name
        if (name == AgentSubagentToolCatalog.TOOL_NAME) {
            val payload = runCatching { JSONObject(outcome.result.content) }.getOrNull() ?: return
            val sources = payload.optJSONArray("sources") ?: return
            for (index in 0 until sources.length()) {
                val item = sources.optJSONObject(index) ?: continue
                val url = item.optString("url")
                val title = if (item.isNull("title")) "" else item.optString("title")
                if (url.isNotBlank()) fetchedWebSources += CitationSource(url = url, title = title)
            }
            return
        }
        if (name != "fetch_url" && name != "web_search") return
        val payload = runCatching { JSONObject(outcome.result.content) }.getOrNull() ?: return
        if (!payload.optBoolean("ok", false)) return
        if (name == "fetch_url") {
            val url = payload.optString("final_url").ifBlank { payload.optString("requested_url") }
            val title = if (payload.isNull("title")) "" else payload.optString("title")
            if (url.isNotBlank()) fetchedWebSources += CitationSource(url = url, title = title)
            return
        }
        val results = payload.optJSONArray("results") ?: return
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            val url = item.optString("url")
            val title = if (item.isNull("title")) "" else item.optString("title")
            if (url.isNotBlank()) searchedWebSources += CitationSource(url = url, title = title)
        }
    }

    private fun steeringPrompt(supplement: String): String =
        "用户补充指令：$supplement\n\n请基于当前任务上下文继续执行，不要从头重复已经完成或已经验证过的操作。"

    private fun steeringMessage(supplement: String): AgentMessage.User =
        AgentMessage.userText(
            text = steeringPrompt(supplement),
            messageId = "user-$operationId-supplement-${++supplementIndex}",
            origin = AgentUserTurnOrigin.STEERING,
        )

    private fun wrapUpReminderMessage(round: Int, text: String): AgentMessage.User =
        AgentMessage.userText(
            text = text,
            messageId = "user-$operationId-guard-$round-${++supplementIndex}",
            origin = AgentUserTurnOrigin.STEERING,
        )

    private fun toolBatchSignature(toolCalls: List<AgentModelClient.ToolCall>): String =
        toolCalls.joinToString("\u001f") { call ->
            "${call.name.trim()}:${call.argumentsJson.trim()}"
        }

    /**
     * 收尾拦截的续跑指令：模型承诺了「下一步/要继续」却不再调工具时注入，把控制权推回工具循环。
     * 复用 steering 的消息形态，但不标记 _eta_steering，避免被当作用户插话而干扰 steering 语义。
     */
    private fun autoContinueMessage(): JSONObject =
        AgentConversationCodec.userTextMessage(
            "你刚才的回复里说了要继续或列出了下一步，但没有实际调用任何工具就结束了。" +
                "请不要停在计划或汇报；继续用工具执行剩余任务，直到全部完成再一次性汇报结果。"
        ).put("_eta_message_id", "user-$operationId-auto-continue-${++supplementIndex}")

    /** 判定这轮是「承诺要继续、却没有实际动作」的收尾（正文含继续/下一步等，但已无工具调用）。 */
    private fun isClosingWithoutAction(content: String): Boolean =
        AgentCompletionGauge.isClosingWithoutAction(content)

    /** 用户最近是否明确要求「一直跑到完成」。只在最近一条真实用户消息里判定，避免把历史指令无限外推。 */
    private fun userRequestedCompletion(): Boolean {
        for (index in messages.length() - 1 downTo 0) {
            val message = messages.optJSONObject(index) ?: continue
            if (message.optBoolean("_eta_steering")) continue
            if (message.optString("role") != "user") continue
            val text = providerMessageText(message.opt("content"))
            if (text.isBlank()) continue
            return AgentCompletionGauge.isCompletionDirective(text)
        }
        return false
    }

    private fun executeToolBatch(
        round: Int,
        toolCalls: List<AgentModelClient.ToolCall>,
        stopReason: AssistantStopReason,
    ): List<ToolOutcome> {
        if (stopReason != AssistantStopReason.TOOL_USE) {
            return toolCalls.map { call ->
                when (stopReason) {
                    AssistantStopReason.OUTPUT_LIMIT -> rejectedToolOutcome(
                        round, call, "TRUNCATED_TOOL_CALL",
                        "模型输出达到长度上限，工具参数可能不完整；本次调用未执行，请重新提交完整参数。",
                    )
                    else -> rejectedToolOutcome(
                        round, call, "UNEXPECTED_TOOL_CALL",
                        "模型在 ${stopReason.name} 终止状态下返回了工具调用；本批调用未执行，请重新规划。",
                    )
                }
            }
        }

        val outcomes = mutableListOf<ToolOutcome>()
        var index = 0
        while (index < toolCalls.size) {
            val current = toolCalls[index]
            if (current.name == AgentSubagentToolCatalog.TOOL_NAME && current.name in availableToolNames) {
                val parallelBatch = mutableListOf<AgentModelClient.ToolCall>()
                while (
                    index < toolCalls.size &&
                    toolCalls[index].name == AgentSubagentToolCatalog.TOOL_NAME &&
                    toolCalls[index].name in availableToolNames
                ) {
                    parallelBatch += toolCalls[index].copy(round = round)
                    index += 1
                }
                if (parallelBatch.size == 1) {
                    outcomes += executeTool(round, parallelBatch.single())
                } else {
                    outcomes += executeParallelSubagents(round, parallelBatch)
                }
            } else {
                outcomes += executeTool(round, current.copy(round = round))
                index += 1
            }
        }
        return outcomes
    }

    private fun executeParallelSubagents(
        round: Int,
        calls: List<AgentModelClient.ToolCall>,
    ): List<ToolOutcome> {
        runController.throwIfCancelled()
        calls.forEach { toolCall ->
            synchronized(toolBatchLock) {
                onEvent(
                    AgentEvent.ToolStarted(
                        round = round,
                        toolCallId = toolCall.id,
                        name = toolCall.name,
                        argsPreview = traceFormatter.summarizeArguments(toolCall),
                        command = traceFormatter.displayCommand(toolCall),
                    ),
                )
            }
        }
        val outcomes = runBlocking(Dispatchers.IO) {
            supervisorScope {
                calls.map { toolCall ->
                    async {
                        val toolStartMs = monotonicNowMs()
                        val result = try {
                            toolExecutor.execute(toolCall)
                        } catch (throwable: Exception) {
                            if (runController.isCancelled) {
                                AgentModelClient.ToolResult(
                                    content = JSONObject()
                                        .put("ok", false)
                                        .put("code", "SUBAGENT_CANCELLED")
                                        .put("message", "已停止")
                                        .toString(),
                                )
                            } else {
                                AgentModelClient.ToolResult(
                                    content = JSONObject()
                                        .put("ok", false)
                                        .put("code", "TOOL_ERROR")
                                        .put("message", throwable.message ?: throwable.javaClass.simpleName)
                                        .toString(),
                                )
                            }
                        }
                        val elapsedMs = (monotonicNowMs() - toolStartMs).coerceAtLeast(0L)
                        synchronized(toolBatchLock) {
                            if (result.sensitive || AgentSensitiveToolPolicy.isSensitive(toolCall.name)) {
                                sensitiveToolCallIds += toolCall.id
                            }
                            if (!runController.isCancelled) {
                                turnMetrics.recordToolMs(elapsedMs)
                                emitToolFinished(round, toolCall, result)
                            }
                        }
                        ToolOutcome(toolCall, result)
                    }
                }.awaitAll()
            }
        }
        runController.throwIfCancelled()
        return outcomes
    }

    /**
     * 记录本次工具调用的「工具名 + 规范化参数」签名，连续重复时排入提醒。
     *
     * 规范化：折叠空白，避免「同样命令只因格式微差就绕过检测」。
     * 只保留最近一次签名——中间夹了别的调用就说明不是死循环，计数归零。
     */
    private fun trackRepeatedToolCall(toolCall: AgentModelClient.ToolCall) {
        val signature = toolCall.name + "|" + toolCall.argumentsJson.trim().replace(Regex("\\s+"), " ")
        if (signature == lastToolSignature) {
            repeatToolStreak += 1
        } else {
            lastToolSignature = signature
            repeatToolStreak = 1
            return
        }
        if (repeatToolStreak == REPEAT_NUDGE_THRESHOLD) {
            pendingRepeatNudge = REPEAT_TOOL_NUDGE.format(toolCall.name, repeatToolStreak)
        }
    }

    private fun executeTool(
        round: Int,
        toolCall: AgentModelClient.ToolCall,
    ): ToolOutcome {
        runController.throwIfCancelled()
        if (toolCall.name !in availableToolNames) {
            return rejectedToolOutcome(
                round = round,
                toolCall = toolCall,
                code = "TOOL_NOT_AVAILABLE",
                message = "工具未在本轮能力目录中提供，请使用当前可用工具",
            )
        }
        val roundCall = if (toolCall.round == round) toolCall else toolCall.copy(round = round)
        trackRepeatedToolCall(roundCall)
        onEvent(
            AgentEvent.ToolStarted(
                round = round,
                toolCallId = roundCall.id,
                name = roundCall.name,
                argsPreview = traceFormatter.summarizeArguments(roundCall),
                command = traceFormatter.displayCommand(roundCall),
            )
        )

        val toolStartMs = monotonicNowMs()
        val result = try {
            toolExecutor.execute(roundCall)
        } catch (throwable: Exception) {
            runController.throwIfCancelled()
            AgentModelClient.ToolResult(
                content = JSONObject()
                    .put("ok", false)
                    .put("code", "TOOL_ERROR")
                    .put("message", throwable.message ?: throwable.javaClass.simpleName)
                    .toString(),
            )
        }
        turnMetrics.recordToolMs((monotonicNowMs() - toolStartMs).coerceAtLeast(0L))
        if (result.sensitive || AgentSensitiveToolPolicy.isSensitive(roundCall.name)) {
            sensitiveToolCallIds += roundCall.id
        }

        emitToolFinished(round, roundCall, result)
        return ToolOutcome(roundCall, result)
    }

    private fun rejectedToolOutcome(
        round: Int,
        toolCall: AgentModelClient.ToolCall,
        code: String,
        message: String,
    ): ToolOutcome {
        onEvent(
            AgentEvent.ToolStarted(
                round = round,
                toolCallId = toolCall.id,
                name = toolCall.name,
                argsPreview = traceFormatter.summarizeArguments(toolCall),
                command = traceFormatter.displayCommand(toolCall),
            )
        )
        val result = AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
            // 被拒调用一律保守脱敏：未执行拿不到结果的动态敏感标记（如 set_device_state 的
            // mobile_data/night_light 分支），仅按名单判会三连穿透（不脱敏落盘→prune 不命中→
            // 压缩判定不命中），原始参数永久留在模型可见历史。错误码与 message 保留供排障。
            sensitive = true,
        )
        sensitiveToolCallIds += toolCall.id
        emitToolFinished(round, toolCall, result)
        return ToolOutcome(toolCall, result)
    }

    private fun emitToolFinished(
        round: Int,
        toolCall: AgentModelClient.ToolCall,
        result: AgentModelClient.ToolResult,
    ) {
        onEvent(
            AgentEvent.ToolFinished(
                round = round,
                toolCallId = toolCall.id,
                name = toolCall.name,
                resultSummary = traceFormatter.summarizeResult(toolCall.name, result),
                imageCount = result.images.size,
                imageBytes = result.images.sumOf { it.bytes },
                success = traceFormatter.isSuccessResult(result),
                command = result.command,
            )
        )
    }

    private fun appendToolImages(
        round: Int,
        outcomes: List<ToolOutcome>,
    ) {
        // 每个已完成结果立即落盘；图片观察仍统一放在完整工具批次之后。
        val imageOutcomes = outcomes.filter { outcome -> outcome.result.images.isNotEmpty() }
        if (imageOutcomes.isEmpty()) {
            return
        }

        // 工具截图是瞬时观察，不是会话资产。下一次思考消费后立即删除。
        // 预算闸门：并行多图会叠加进同一请求，超过单请求图片预算（Anthropic 约 3.67MB、
        // 其余渠道约 8MB）或单批张数上限时，多出的图片截断并明示省略数量，不静默丢。
        val requestImageBudget = ModelImageBudget.forProviderType(config.providerType)
        var keptBytes = 0
        var keptCount = 0
        var omittedImages = 0
        val keptOutcomeImages = imageOutcomes.map { outcome ->
            val kept = outcome.result.images.filter { image ->
                if (keptCount >= MAX_REQUEST_IMAGES || keptBytes + image.bytes > requestImageBudget.maxEncodedBytes) {
                    omittedImages += 1
                    false
                } else {
                    keptCount += 1
                    keptBytes += image.bytes
                    true
                }
            }
            outcome to kept
        }
        val keptOutcomes = keptOutcomeImages.filter { (_, kept) -> kept.isNotEmpty() }
        val omissionNote = if (omittedImages > 0) {
            "\n（已省略 $omittedImages 张（超出单请求图片预算））"
        } else {
            ""
        }
        if (provider.capabilities.toolResultImages) {
            pendingToolResultImages = keptOutcomes.associate { (outcome, kept) -> outcome.call.id to kept }
            if (omittedImages > 0) {
                pendingToolImageMessage = AgentConversationCodec.userTextMessage(
                    "图片观察：已省略 $omittedImages 张（超出单请求图片预算）。",
                ).put("_eta_observation", true).also(messages::put)
            }
        } else {
            val images = keptOutcomes.flatMap { (_, kept) -> kept }
            val toolNames = imageOutcomes
                .map { outcome -> outcome.call.name }
                .distinct()
                .joinToString(", ")
            pendingToolImageMessage = AgentMessage.user(
                text = "图片观察：以下 ${images.size} 张图片是工具 $toolNames 刚刚实际返回的结果，" +
                    "是本次对话中最新的图片内容。用户之前发送的附件图片不是工具返回，不要把它们当成工具结果。" +
                    "若与历史图片或用户附件混淆，以本条消息内的图片为准。" + omissionNote,
                images = images,
                origin = AgentUserTurnOrigin.OBSERVATION,
            ).also(messages::add)
        }

        imageOutcomes.forEach { outcome ->
            onEvent(
                AgentEvent.ToolImagesAttached(
                    round = round,
                    toolName = outcome.call.name,
                    imageCount = outcome.result.images.size,
                    imageBytes = outcome.result.images.sumOf { it.bytes },
                )
            )
        }
    }

    private fun clearPendingToolImages() {
        pendingToolResultImages = emptyMap()
        val pending = pendingToolImageMessage ?: return
        pendingToolImageMessage = null
        val index = messages.indexOfLast { it === pending }
        if (index >= 0) {
            messages.removeAt(index)
        }
    }

    private fun ProviderEvent.toAgentEvent(round: Int): AgentEvent? =
        when (this) {
            ProviderEvent.RequestStarted -> AgentEvent.ProviderRequestStarted(round)
            is ProviderEvent.ResponseHeaders -> AgentEvent.ProviderResponseStarted(round, httpCode)
            is ProviderEvent.BlockStart -> AgentEvent.AssistantBlockStart(
                round = round,
                kind = kind.toRuntimeKind(),
                index = index,
                blockId = blockId,
                name = name,
                startedAtEpochMs = if (kind == AssistantBlockKind.THINKING) System.currentTimeMillis() else null,
            )
            is ProviderEvent.BlockDelta -> AgentEvent.AssistantBlockDelta(
                round = round,
                kind = kind.toRuntimeKind(),
                index = index,
                deltaChars = delta.length,
                delta = delta,
            )
            is ProviderEvent.BlockEnd -> AgentEvent.AssistantBlockEnd(
                round = round,
                kind = kind.toRuntimeKind(),
                index = index,
                blockId = blockId,
                name = name,
                contentChars = content.length,
                replacementContent = content.takeIf { replaceContent },
                elapsedMs = if (kind == AssistantBlockKind.THINKING) {
                    thinkingBlockStartMs.remove(round to index)
                        ?.let { startedAt -> (monotonicNowMs() - startedAt).coerceAtLeast(0L) }
                } else {
                    null
                },
                sources = sources,
            )
            is ProviderEvent.Usage -> AgentEvent.UsageReceived(round = round, usage = usage)
            is ProviderEvent.HostedToolStarted -> AgentEvent.HostedToolStarted(
                round = round,
                toolCallId = id,
                name = name,
            )
            is ProviderEvent.HostedToolFinished -> AgentEvent.HostedToolFinished(
                round = round,
                toolCallId = id,
                name = name,
                success = success,
            )
            is ProviderEvent.Completed -> null
        }

    private fun AssistantBlockKind.toRuntimeKind(): AgentEvent.AssistantBlockKind =
        when (this) {
            AssistantBlockKind.TEXT -> AgentEvent.AssistantBlockKind.TEXT
            AssistantBlockKind.THINKING -> AgentEvent.AssistantBlockKind.THINKING
            AssistantBlockKind.TOOL_CALL -> AgentEvent.AssistantBlockKind.TOOL_CALL
        }

    private fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L

    private class TurnMetricsAccumulator {
        private var stepCount: Int = 0
        private var llmMs: Long = 0L
        private var toolMs: Long = 0L
        private var ttftMs: Long = 0L
        private var ttftSteps: Int = 0
        private var decodeMs: Long = 0L
        private var decodeTokens: Int = 0
        private var contextTokens: Int? = null
        private var inputTokens: Int? = null
        private var outputTokens: Int? = null
        private var reasoningTokens: Int? = null
        private var cachedTokens: Int? = null
        private var cacheWriteTokens: Int? = null

        fun reset() {
            stepCount = 0
            llmMs = 0L
            toolMs = 0L
            ttftMs = 0L
            ttftSteps = 0
            decodeMs = 0L
            decodeTokens = 0
            contextTokens = null
            inputTokens = null
            outputTokens = null
            reasoningTokens = null
            cachedTokens = null
            cacheWriteTokens = null
        }

        fun recordStep(
            stepLlmMs: Long,
            stepTtftMs: Long?,
            stepDecodeMs: Long?,
            stepUsage: AgentTokenUsage?,
            stepPromptTokens: Int? = null,
        ): AgentTokenUsage {
            stepCount += 1
            llmMs += stepLlmMs.coerceAtLeast(0L)
            if (stepTtftMs != null) {
                ttftMs += stepTtftMs.coerceAtLeast(0L)
                ttftSteps += 1
            }
            val stepOut = stepUsage?.outputTokens
            if (stepDecodeMs != null && stepOut != null && stepOut > 0) {
                decodeMs += stepDecodeMs.coerceAtLeast(0L)
                decodeTokens += stepOut
            }
            stepUsage?.contextTokens?.let { contextTokens = it }
            (stepPromptTokens ?: stepUsage?.inputTokens)?.let { inputTokens = (inputTokens ?: 0) + it }
            stepUsage?.outputTokens?.let { outputTokens = (outputTokens ?: 0) + it }
            stepUsage?.reasoningTokens?.let { reasoningTokens = (reasoningTokens ?: 0) + it }
            stepUsage?.cachedTokens?.let { cachedTokens = (cachedTokens ?: 0) + it }
            stepUsage?.cacheWriteTokens?.let { cacheWriteTokens = (cacheWriteTokens ?: 0) + it }
            return AgentTokenUsage(
                contextTokens = contextTokens,
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                reasoningTokens = reasoningTokens,
                cachedTokens = cachedTokens,
                cacheWriteTokens = cacheWriteTokens,
                requestKind = AgentTokenUsage.REQUEST_KIND_CHAT,
                stepCount = stepCount.takeIf { it > 0 },
                llmMs = llmMs.takeIf { stepCount > 0 },
                toolMs = toolMs.takeIf { it > 0L },
                ttftMs = ttftMs.takeIf { ttftSteps > 0 },
                ttftSteps = ttftSteps.takeIf { it > 0 },
                decodeMs = decodeMs.takeIf { decodeTokens > 0 && it > 0L },
                decodeTokens = decodeTokens.takeIf { decodeMs > 0L && it > 0 },
            )
        }

        fun recordToolMs(elapsedMs: Long) {
            toolMs += elapsedMs.coerceAtLeast(0L)
        }
    }

    companion object {
        private const val REPEAT_BREAKER_WARN_AT = 3
        private const val REPEAT_BREAKER_FORCE_WRAP_UP = 6
    }
}

/** 连续多少次完全相同的调用才提醒（3 次：1 次可能是巧合，2 次可能还在等状态）。 */
private val MEMORY_READ_RESULT_TOOLS = setOf("memory_get", "character_memory_get")
/** 单请求观察图片张数上限（与跨进程图片传输上限一致）。 */
private const val MAX_REQUEST_IMAGES = 8

private const val REPEAT_NUDGE_THRESHOLD = 3

private const val REPEAT_TOOL_NUDGE =
    "[系统提醒] 你已经连续 %2\$d 次用完全相同的参数调用 %1\$s，输出不会变化。" +
        "如果是在等状态变化，请先确认状态确实变了；否则换一种方法，或说明卡在哪里。"

/** 连续空回合的纠偏上限；用尽后按「没有返回文字」自然收尾，而不是让整次运行失败。 */
private const val MAX_EMPTY_ROUND_NUDGES = 2

/** 收尾拦截的连续自动续跑上限；超过即认为任务真的做完了，放行收尾，防止无限空转。 */
private const val MAX_AUTO_CONTINUE_ROUNDS = 2

private const val EMPTY_ROUND_NUDGE =
    "上一轮只产生了思考内容，既没有正文也没有工具调用。" +
        "请直接输出给用户的答复正文；如果任务还需要继续执行，请给出工具调用。"

/**
 * 纠偏预算用尽后的收尾正文。
 *
 * 不返回空串：空正文在界面上等于「什么都没发生」，用户只能重述需求；
 * 而此前跑过的工具与结果其实都还在会话里。这里明确说明现状与下一步可做什么。
 */
private const val EMPTY_ROUND_FALLBACK =
    "（模型这一轮只产生了思考内容，没有生成正文。）\n\n" +
        "此前已完成的操作和结果都保留在会话里，可以直接说「继续」，或者换个说法再问一次。"
