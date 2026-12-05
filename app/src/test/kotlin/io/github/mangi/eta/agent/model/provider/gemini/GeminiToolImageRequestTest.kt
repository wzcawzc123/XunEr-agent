package io.github.mangi.eta.agent.model.provider.gemini

import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.provider.AgentModelClient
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
 * 看不到图片像素。真因是 `start`（本轮 live 窗口起点）的回退判定只排除 `_eta_observation`，
 * 尾随在观察消息之后的瞬态 user 消息（`_eta_nudge` 重复调用提醒 / `_eta_steering` 插话）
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

    private fun toolAssistant(): JSONObject =
        JSONObject().put("role", "assistant").put("content", "").put(
            "tool_calls",
            JSONArray().put(
                JSONObject().put("id", "call-1").put("type", "function").put(
                    "function", JSONObject().put("name", "read_image").put("arguments", "{\"path\":\"/a\"}"),
                ),
            ),
        )

    private fun imageObservation(vararg markers: String): JSONObject =
        AgentConversationCodec.userMessage(
            text = "图片观察",
            images = markers.map { marker ->
                AgentModelClient.ModelImage(
                    reference = "data:image/png;base64,$marker",
                    mimeType = "image/png",
                    bytes = 4,
                    source = "tool_read_image",
                )
            },
        ).put("_eta_observation", true)

    private fun baseMessages(trailing: JSONObject?): JSONArray {
        val messages = JSONArray()
            .put(AgentConversationCodec.userTextMessage("读图"))
            .put(toolAssistant())
            .put(JSONObject().put("role", "tool").put("tool_call_id", "call-1")
                .put("content", JSONObject().put("ok", true).put("image_attached", true).toString()))
            .put(imageObservation("STE=", "MkI=", "M1g="))
        trailing?.let(messages::put)
        return messages
    }

    private fun nudge(): JSONObject =
        AgentConversationCodec.userTextMessage("你已连续重复调用同一工具").put("_eta_nudge", true)

    private fun steering(): JSONObject =
        AgentConversationCodec.userTextMessage("顺便点确认").put("_eta_steering", true)

    @Test
    fun interactionsObservationImagesSurviveTrailingNudge() {
        val body = GeminiInteractionsRequest
            .build(config(ProviderTypes.GEMINI), baseMessages(nudge()), JSONArray())
            .toString()
        listOf("STE=", "MkI=", "M1g=").forEach { marker ->
            assertTrue("Gemini Interactions 丢失观察图片 $marker", body.contains(marker))
        }
    }

    @Test
    fun interactionsObservationImagesSurviveTrailingSteering() {
        val body = GeminiInteractionsRequest
            .build(config(ProviderTypes.GEMINI), baseMessages(steering()), JSONArray())
            .toString()
        listOf("STE=", "MkI=", "M1g=").forEach { marker ->
            assertTrue("Gemini Interactions 丢失观察图片 $marker", body.contains(marker))
        }
    }

    @Test
    fun vertexToolResultImagesSurviveTrailingNudge() {
        val messages = baseMessages(nudge())
        // 模拟 Vertex 流式层 attachVertexParts 的真实形态：assistant 携带原生 functionCall parts。
        val parts = JSONArray().put(
            JSONObject().put("functionCall",
                JSONObject().put("name", "read_image").put("id", "call-1").put("args", JSONObject())),
        )
        GeminiEphemeralState.attachVertexParts(messages.getJSONObject(1), parts)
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
            .build(config(ProviderTypes.GEMINI), messages, JSONArray(), ProviderRequestPurpose.CHAT, toolResultImages)
            .toString()
        assertTrue("Vertex 丢失工具图片", body.contains("STE="))
    }

    @Test
    fun vertexOrphanToolResultImagesStillReachTheModel() {
        // 原生 parts 缺失（无法回挂 functionResponse）时，图片仍须以用户回合送出，不得静默丢。
        val messages = JSONArray()
            .put(AgentConversationCodec.userTextMessage("读图"))
            .put(toolAssistant())
            .put(JSONObject().put("role", "tool").put("tool_call_id", "call-1")
                .put("content", JSONObject().put("ok", true).put("image_attached", true).toString()))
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
            .build(config(ProviderTypes.GEMINI), messages, JSONArray(), ProviderRequestPurpose.CHAT, toolResultImages)
            .toString()
        assertTrue("Vertex 孤儿工具图片被静默丢弃", body.contains("STE="))
    }
}
