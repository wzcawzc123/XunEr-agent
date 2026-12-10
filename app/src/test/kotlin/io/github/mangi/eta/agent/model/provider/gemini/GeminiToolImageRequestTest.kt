package io.github.mangi.eta.agent.model.provider.gemini

import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.AgentUserTurnOrigin
import io.github.mangi.eta.agent.model.ProviderReplayOrigin
import io.github.mangi.eta.agent.model.ProviderReplayState
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.ProviderTypes
import io.github.mangi.eta.data.model.ReasoningEffort
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁死 Gemini 系请求编码的图片注入：并行工具图片与观察图片不得被降级成纯文本历史。
 *
 * 回归背景（真机）：一次性并行调用 2-3 个 read_image 时模型只收到工具 JSON 元信息、
 * 看不到图片像素。真因是 `start`（本轮 live 窗口起点）的回退判定只排除 observation，
 * 尾随在观察消息之后的瞬态 user 消息（NUDGE 重复调用提醒 / STEERING 插话）
 * 被误判为真实用户回合并把其之前的整批工具图片降级进 text-only 历史。
 */
internal class GeminiToolImageRequestTest {
    private fun config(providerType: String) = AgentModelClient.ModelConfig(
        providerType = providerType,
        baseUrl = "https://example.invalid",
        apiKey = "test",
        model = "gemini-test",
        systemPrompt = "",
        reasoningEffort = ReasoningEffort.DEFAULT,
        geminiEndpointMode = GeminiEndpointMode.AI_STUDIO,
    )

    private fun toolAssistant(replay: ProviderReplayState? = null): AgentMessage.Assistant =
        AgentMessage.assistant(
            toolCalls = listOf(
                AgentModelClient.ToolCall(id = "call-1", name = "read_image", argumentsJson = "{\"path\":\"/a\"}"),
            ),
            replayState = replay,
        )

    private fun toolResultMessage(): AgentMessage.ToolResult = AgentMessage.ToolResult(
        toolCallId = "call-1",
        content = JSONObject().put("ok", true).put("image_attached", true).toString(),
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
        add(toolResultMessage())
        add(imageObservation("STE=", "MkI=", "M1g="))
        trailing?.let(::add)
    }

    private fun nudge(): AgentMessage =
        AgentMessage.userText("你已连续重复调用同一工具", origin = AgentUserTurnOrigin.NUDGE)

    private fun steering(): AgentMessage =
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
        // 模拟 Vertex 流式层的真实形态：assistant 携带原生 functionCall parts。
        val parts = JSONArray().put(
            JSONObject().put(
                "functionCall",
                JSONObject().put("name", "read_image").put("id", "call-1").put("args", JSONObject()),
            ),
        )
        val messages = buildList {
            add(AgentMessage.userText("读图"))
            add(
                toolAssistant(
                    ProviderReplayState.VertexGenerateContent(
                        partsJson = listOf(parts.getJSONObject(0).toString()),
                        hasFunctionCall = true,
                        origin = ProviderReplayOrigin.of(EndpointKind.VERTEX_GENERATE_CONTENT),
                    ),
                ),
            )
            add(toolResultMessage())
            add(imageObservation("STE=", "MkI=", "M1g="))
            add(nudge())
        }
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
        assertTrue("Vertex 丢失工具图片", body.contains("STE="))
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
