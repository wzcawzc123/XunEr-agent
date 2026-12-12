package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.AssistantStopReason
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 并行工具图片保真度：一批 read_image 返回的多张图片必须全部活到「下一次请求」，
 * 与各 Provider 请求编码两条路径。
 *
 * 迁移自 fork 的 JSONArray 版本：上游已把消息模型改成强类型 AgentMessage。
 */
internal class AgentParallelToolImageTest {
    private class RecordingProvider(
        private val toolResultImagesCap: Boolean,
        private val responses: List<AgentMessage.Assistant>,
    ) : AgentProviderClient {
        override val id: String = "recording"
        override val capabilities: ProviderCapabilities = ProviderCapabilities(
            endpoint = EndpointKind.CHAT_COMPLETIONS,
            toolResultImages = toolResultImagesCap,
        )

        val requests = mutableListOf<List<AgentMessage>>()
        val imageMaps = mutableListOf<Map<String, List<AgentModelClient.ModelImage>>>()
        private var index = 0

        override fun complete(
            request: ProviderRequest,
            runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            requests += request.messages
            imageMaps += request.toolResultImages
            return ProviderResponse(responses[index++])
        }
    }

    private fun toolCall(id: String, arguments: String? = null) = AgentModelClient.ToolCall(
        id = id,
        name = "read_image",
        argumentsJson = arguments ?: """{"path":"/img/$id"}""",
    )

    private fun assistantWithCalls(ids: List<String>, arguments: String? = null): AgentMessage.Assistant =
        AgentMessage.assistant(
            toolCalls = ids.map { id -> toolCall(id, arguments) },
            stopReason = AssistantStopReason.TOOL_USE,
            rawStopReason = "tool_calls",
        )

    private fun assistantStop(): AgentMessage.Assistant =
        AgentMessage.assistant(
            content = "完成",
            stopReason = AssistantStopReason.END_TURN,
            rawStopReason = "stop",
        )

    private fun modelConfig() = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid/v1",
        apiKey = "test-key",
        model = "test-model",
        contextWindow = 128_000,
        systemPrompt = "",
        browserTools = false,
        terminalTools = true,
    )

    private val imagesByCall = mapOf(
        "c1" to "data:image/png;base64,STE=",
        "c2" to "data:image/png;base64,MkI=",
        "c3" to "data:image/png;base64,M1g=",
    )
    private val markers = listOf("STE=", "MkI=", "M1g=")

    private fun runParallelImageBatch(
        toolResultImagesCap: Boolean,
        imageBytes: Int = 4,
    ): RecordingProvider {
        val provider = RecordingProvider(
            toolResultImagesCap,
            listOf(assistantWithCalls(listOf("c1", "c2", "c3")), assistantStop()),
        )
        AgentModelClient.complete(
            config = modelConfig(),
            prompt = "读图",
            toolExecutor = AgentModelClient.ToolExecutor { call ->
                AgentModelClient.ToolResult(
                    content = JSONObject().put("ok", true).put("tool", "read_image")
                        .put("path", call.argumentsJson).put("image_attached", true).toString(),
                    images = listOf(
                        AgentModelClient.ModelImage(
                            reference = imagesByCall.getValue(call.id),
                            mimeType = "image/png",
                            bytes = imageBytes,
                            source = "tool_read_image",
                        ),
                    ),
                )
            },
            provider = provider,
        )
        return provider
    }

    @Test
    fun parallelToolImagesAllReachTheNextRequestObservationMessage() {
        val provider = runParallelImageBatch(toolResultImagesCap = false)
        val request = provider.requests[1].toString()
        markers.forEach { marker ->
            assertTrue("观察消息缺少图片 $marker", request.contains(marker))
        }
    }

    @Test
    fun parallelToolImagesAllReachTheToolResultImageMap() {
        val provider = runParallelImageBatch(toolResultImagesCap = true)
        val map = provider.imageMaps[1]
        assertEquals(setOf("c1", "c2", "c3"), map.keys)
        markers.forEachIndexed { index, marker ->
            val callId = listOf("c1", "c2", "c3")[index]
            assertEquals(marker, map[callId]?.single()?.reference?.substringAfter("base64,"))
        }
    }

    @Test
    fun trailingNudgeDoesNotDemoteParallelToolImages() {
        // 并行 read_image 之后紧跟一条纠偏提醒（NUDGE，排在观察消息之后）。
        // 历史 bug：Gemini 系请求编码把 nudge/steering 误判为「真实用户回合起点」，
        // 把它之前的整批工具图片降级成纯文本历史。此测试端到端锁死「图片必须活到请求编码后」。
        val provider = runParallelImageBatch(toolResultImagesCap = false)
        val baseMessages = provider.requests[1]
        val withNudge = baseMessages + AgentMessage.userText(
            "系统提醒：请检查是否在原地打转。",
            origin = AgentUserTurnOrigin.NUDGE,
        )
        val encoded = io.github.mangi.eta.agent.model.provider.gemini.GeminiInteractionsRequest
            .build(
                AgentModelClient.ModelConfig(
                    providerType = io.github.mangi.eta.data.model.ProviderTypes.GEMINI,
                    baseUrl = "https://example.invalid",
                    apiKey = "test",
                    model = "gemini-test",
                    systemPrompt = "",
                    reasoningEffort = io.github.mangi.eta.data.model.ReasoningEffort.DEFAULT,
                ),
                withNudge,
            )
            .toString()
        markers.forEach { marker ->
            assertTrue("尾随提醒导致并行工具图片被降级：缺少 $marker", encoded.contains(marker))
        }
    }

    @Test
    fun observationBudgetGateTruncatesWithExplicitNote() {
        // 每张 3MB，预算 8MB → 第 3 张超预算被截断，观察文字必须明示省略张数。
        val provider = runParallelImageBatch(toolResultImagesCap = false, imageBytes = 3 * 1024 * 1024)
        val request = provider.requests[1].toString()
        assertTrue("截断必须明示省略", request.contains("已省略"))
        assertTrue("预算内图片仍需保留", request.contains("STE="))
        assertTrue("预算内图片仍需保留", request.contains("MkI="))
    }

    @Test
    fun openAiChatCompletionsEncoderKeepsAllParallelImages() {
        val provider = runParallelImageBatch(toolResultImagesCap = false)
        val encoded = io.github.mangi.eta.agent.model.provider.openai.OpenAiRequestMessages
            .forChatCompletions(provider.requests[1])
            .toString()
        markers.forEach { marker ->
            assertTrue("Chat Completions 编码丢失图片 $marker", encoded.contains(marker))
        }
    }

    @Test
    fun openAiResponsesEncoderKeepsAllParallelImages() {
        val provider = runParallelImageBatch(toolResultImagesCap = false)
        val config = modelConfig().copy(
            openAiEndpointMode = io.github.mangi.eta.data.model.OpenAiEndpointMode.RESPONSES,
        )
        val body = io.github.mangi.eta.agent.model.provider.openai.OpenAiResponsesProvider
            .buildRequestJson(config, provider.requests[1])
            .toString()
        assertEquals(3, Regex("\"type\":\"input_image\"").findAll(body).count())
        markers.forEach { marker ->
            assertTrue("Responses 编码丢失图片 $marker", body.contains(marker))
        }
    }

    @Test
    fun singleImageObservationBehaviorUnchanged() {
        val provider = RecordingProvider(
            false,
            listOf(
                assistantWithCalls(listOf("only"), arguments = """{"path":"/a"}"""),
                assistantStop(),
            ),
        )
        AgentModelClient.complete(
            config = modelConfig(),
            prompt = "读图",
            toolExecutor = AgentModelClient.ToolExecutor {
                AgentModelClient.ToolResult(
                    content = JSONObject().put("ok", true).put("image_attached", true).toString(),
                    images = listOf(
                        AgentModelClient.ModelImage(
                            reference = "data:image/png;base64,U0lOR0xF",
                            mimeType = "image/png",
                            bytes = 4,
                            source = "tool_read_image",
                        ),
                    ),
                )
            },
            provider = provider,
        )
        val request = provider.requests[1].toString()
        assertTrue(request.contains("U0lOR0xF"))
        assertFalse("单图不应触发省略提示", request.contains("已省略"))
    }

@Test
    fun trailingRepeatNudgeDoesNotDemoteParallelToolImages() {
        // 三个同名同参的并行 read_image 会触发重复调用提醒（_eta_nudge，只随下一轮请求发出、
        // 排在观察消息之后）。历史 bug：Gemini 系请求编码把它误判为真实用户回合起点，
        // 把其之前的整批工具图片降级成纯文本历史。此测试端到端锁死「图片必须活到请求编码后」。
        val identicalCalls = listOf("c1", "c2", "c3")
        val provider = RecordingProvider(
            false,
            listOf(assistantWithCalls(identicalCalls, arguments = "{\"path\":\"/img/same\"}"), assistantStop()),
        )
        AgentModelClient.complete(
            config = modelConfig(),
            prompt = "读图",
            toolExecutor = AgentModelClient.ToolExecutor { call ->
                AgentModelClient.ToolResult(
                    content = JSONObject().put("ok", true).put("tool", "read_image")
                        .put("path", "/img/same").put("image_attached", true).toString(),
                    images = listOf(
                        AgentModelClient.ModelImage(
                            reference = imagesByCall.getValue(call.id),
                            mimeType = "image/png",
                            bytes = 4,
                            source = "tool_read_image",
                        ),
                    ),
                )
            },
            provider = provider,
        )
        val request = provider.requests[1]
        assertTrue(
            "重复调用提醒未触发，测试场景失效",
            request.any { it is AgentMessage.User && it.origin == AgentUserTurnOrigin.NUDGE },
        )
        val encoded = io.github.mangi.eta.agent.model.provider.gemini.GeminiInteractionsRequest
            .build(
                AgentModelClient.ModelConfig(
                    providerType = io.github.mangi.eta.data.model.ProviderTypes.GEMINI,
                    baseUrl = "https://example.invalid",
                    apiKey = "test",
                    model = "gemini-test",
                    systemPrompt = "",
                    reasoningEffort = io.github.mangi.eta.data.model.ReasoningEffort.DEFAULT,
                ),
                request,
            )
            .toString()
        markers.forEach { marker ->
            assertTrue("尾随提醒导致并行工具图片被降级：缺少 $marker", encoded.contains(marker))
        }
    }
}
