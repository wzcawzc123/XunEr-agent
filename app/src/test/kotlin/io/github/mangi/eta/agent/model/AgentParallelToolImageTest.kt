package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁死「并行多个带图工具结果 → 下一轮请求/观察消息必须包含全部图片」。
 *
 * 回归背景：一次性并行调用多个 read_image（2-3 张）时，模型上下文里看不到图片像素、
 * 只收到工具 JSON 元信息；单独调 1 张正常。真因是 Gemini 系请求编码的「本轮用户请求起点」
 * 回退把尾随瞬态 user 消息（重复调用提醒/空回合纠偏）误判为真实用户回合，整批工具图片
 * 被降级成纯文本历史。此处分别锁 AgentLoop 装配（观察消息 + toolResultImages 映射）
 * 与各 Provider 请求编码两条路径。
 */
internal class AgentParallelToolImageTest {
    private class RecordingProvider(
        private val toolResultImagesCap: Boolean,
        private val responses: List<JSONObject>,
    ) : AgentProviderClient {
        override val id: String = "recording"
        override val capabilities: ProviderCapabilities = ProviderCapabilities(
            endpoint = EndpointKind.CHAT_COMPLETIONS,
            streamingText = true,
            streamingToolCalls = true,
            imageInput = true,
            toolResultImages = toolResultImagesCap,
            strictTools = false,
            parallelToolCalls = false,
        )

        val requests = mutableListOf<JSONArray>()
        val imageMaps = mutableListOf<Map<String, List<AgentModelClient.ModelImage>>>()
        private var index = 0

        override fun complete(
            request: ProviderRequest,
            runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            requests += JSONArray(request.messages.toString())
            imageMaps += request.toolResultImages
            return ProviderResponse(responses[index++])
        }
    }

    private fun assistantWithCalls(ids: List<String>, arguments: String? = null): JSONObject =
        JSONObject()
            .put("role", "assistant")
            .put("content", "")
            .put("finish_reason", "tool_calls")
            .put(
                "tool_calls",
                JSONArray().also { calls ->
                    ids.forEach { id ->
                        calls.put(
                            JSONObject().put("id", id).put("type", "function").put(
                                "function",
                                JSONObject().put("name", "read_image")
                                    .put("arguments", arguments ?: "{\"path\":\"/img/$id\"}"),
                            ),
                        )
                    }
                },
            )

    private fun assistantStop(): JSONObject =
        JSONObject().put("role", "assistant").put("content", "完成").put("finish_reason", "stop")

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
        assertTrue("重复调用提醒未触发，测试场景失效", request.toString().contains("_eta_nudge"))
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
                JSONArray(),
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
            .buildRequestJson(config, provider.requests[1], JSONArray())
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
                JSONObject().put("role", "assistant").put("content", "")
                    .put("finish_reason", "tool_calls")
                    .put("tool_calls", JSONArray().put(
                        JSONObject().put("id", "only").put("type", "function").put(
                            "function", JSONObject().put("name", "read_image").put("arguments", "{\"path\":\"/a\"}"),
                        ),
                    )),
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
}
