package io.github.mangi.eta.agent.model.provider.gemini

import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.AgentUserTurnOrigin
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.data.model.ProviderTypes
import io.github.mangi.eta.data.model.GeminiEndpointMode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁死 Gemini 系请求编码的图片注入：并行工具图片与观察图片不得被降级成纯文本历史。
 *
 * 迁移自 fork 的 JSONArray 版本：上游已把消息模型改成强类型 AgentMessage，
 * 这里改用 AgentMessage.user / toolResult 构造等价历史。
 */
internal class GeminiToolImageRequestTest {
    private fun config(
        providerType: String,
        endpointMode: String = GeminiEndpointMode.AI_STUDIO,
    ) = AgentModelClient.ModelConfig(
        providerType = providerType,
        baseUrl = "https://example.invalid",
        apiKey = "fixture",
        model = "fixture",
        systemPrompt = "固定约束",
        contextWindow = 128_000,
        geminiEndpointMode = endpointMode,
        reasoningEffort = io.github.mangi.eta.data.model.ReasoningEffort.DEFAULT,
    )

    private fun toolCall() = AgentModelClient.ToolCall(
        id = "call-1",
        name = "read_image",
        argumentsJson = """{"path":"/a"}""",
    )

    private fun toolAssistant(): AgentMessage.Assistant =
        AgentMessage.assistant(
            toolCalls = listOf(toolCall()),
            stopReason = io.github.mangi.eta.agent.model.provider.AssistantStopReason.TOOL_USE,
            rawStopReason = "tool_calls",
        )

    /** 工具结果消息；原生 parts 缺失时图片只能靠 toolResultImages 旁路送出。 */
    private fun toolResultMessage(): AgentMessage.ToolResult =
        AgentMessage.ToolResult(
            toolCallId = "call-1",
            content = """{"ok":true}""",
            toolName = "read_image",
        )

    private fun imageObservation(vararg markers: String): AgentMessage.User =
        AgentMessage.user(
            text = "图片观察",
            images = markers.map { marker ->
                AgentModelClient.ModelImage(
                    reference = "data:image/png;base64,$marker",
                    mimeType = "image/png",
                    bytes = 4,
                    source = "tool_read_image",
                )
            },
            origin = AgentUserTurnOrigin.OBSERVATION,
        )

    private fun baseMessages(trailing: AgentMessage?): List<AgentMessage> = buildList {
        add(AgentMessage.userText("读图"))
        add(toolAssistant())
        add(
            AgentMessage.toolResult(
                toolCall = toolCall(),
                result = AgentModelClient.ToolResult(
                    content = JSONObject().put("ok", true).put("image_attached", true).toString(),
                ),
            ),
        )
        add(imageObservation("STE=", "MkI=", "M1g="))
        trailing?.let(::add)
    }

    private fun nudge(): AgentMessage.User =
        AgentMessage.userText("你已连续重复调用同一工具", origin = AgentUserTurnOrigin.NUDGE)

    private fun steering(): AgentMessage.User =
        AgentMessage.userText("顺便点确认", origin = AgentUserTurnOrigin.STEERING)

    @Test
    fun interactionsObservationImagesSurviveTrailingNudge() {
        val body = GeminiInteractionsRequest
            .build(config(ProviderTypes.GEMINI), baseMessages(nudge()))
            .toString()
        listOf("STE=", "MkI=", "M1g=").forEach { marker ->
            assertTrue("Gemini Interactions 丢失观察图片 $marker", body.contains(marker))
        }
    }

    @Test
    fun interactionsObservationImagesSurviveTrailingSteering() {
        val body = GeminiInteractionsRequest
            .build(config(ProviderTypes.GEMINI), baseMessages(steering()))
            .toString()
        listOf("STE=", "MkI=", "M1g=").forEach { marker ->
            assertTrue("Gemini Interactions 丢失观察图片 $marker", body.contains(marker))
        }
    }

    @Test
    fun vertexToolResultImagesSurviveTrailingNudge() {
        val messages = baseMessages(nudge())
        val body = VertexGenerateContentRequest
            .build(
                config(ProviderTypes.GEMINI, GeminiEndpointMode.VERTEX_AI),
                messages,
                toolResultImages = mapOf(
                    "call-1" to listOf(
                        AgentModelClient.ModelImage(
                            reference = "data:image/png;base64,STE=",
                            mimeType = "image/png",
                            bytes = 4,
                            source = "tool_read_image",
                        ),
                    ),
                ),
            )
            .toString()
        assertTrue("Vertex 丢失工具结果图片", body.contains("STE="))
    }

    @Test
    fun vertexObservationImagesSurviveTrailingSteering() {
        val body = VertexGenerateContentRequest
            .build(config(ProviderTypes.GEMINI, GeminiEndpointMode.VERTEX_AI), baseMessages(steering()))
            .toString()
        listOf("STE=", "MkI=", "M1g=").forEach { marker ->
            assertTrue("Vertex 丢失观察图片 $marker", body.contains(marker))
        }
    }

@Test
    fun vertexOrphanToolResultImagesStillReachTheModel() {
        // 原生 parts 缺失（无法回挂 functionResponse）时，图片仍须以用户回合送出，不得静默丢。
        val messages = listOf(
            AgentMessage.userText("读图"),
            toolAssistant(),
            toolResultMessage(),
        )
        val toolResultImages = mapOf(
            "call-1" to listOf(
                AgentModelClient.ModelImage(
                    reference = "data:image/png;base64,STE=",
                    mimeType = "image/png",
                    bytes = 4,
                ),
            ),
        )
        val body = VertexGenerateContentRequest
            .build(config(ProviderTypes.GEMINI), messages, emptyList(), ProviderRequestPurpose.CHAT, toolResultImages)
            .toString()
        assertTrue("Vertex 孤儿工具图片被静默丢弃", body.contains("STE="))
    }
}
