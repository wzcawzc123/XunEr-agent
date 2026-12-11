package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSensitiveTranscriptTest {
    @Test
    fun memoryToolArgumentsAndResultsAreAlwaysSensitive() {
        assertTrue(AgentSensitiveToolPolicy.isSensitive("memory_get"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("memory_write"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("search_coloros_memories"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("search_notification_history"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("recent_app_activity"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("get_health_summary"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("search_personal_orders"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("search_bills"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("mcp_server_search_deadbeef"))
    }

    @Test
    fun sensitiveToolArgumentsAndResultAreRemovedTogether() {
        val callId = "call_sensitive"
        val messages = listOf(
            AgentMessage.assistant(
                toolCalls = listOf(
                    AgentModelClient.ToolCall(
                        id = callId,
                        name = "set_setting",
                        argumentsJson = """{"namespace":"global","key":"demo","value":"敏感值"}""",
                    ),
                ),
            ),
            AgentMessage.ToolResult(
                toolCallId = callId,
                content = """{"ok":true,"password":"secret-value"}""",
            ),
        )

        val encoded = AgentConversationCodec.transcript(
            messages = messages,
            startIndex = 0,
            sensitiveToolCallIds = setOf(callId),
        ).joinToString { it.content + it.toolCallsJson }

        assertFalse(encoded.contains("敏感值"))
        assertFalse(encoded.contains("secret-value"))
        assertTrue(
            "参数应被脱敏占位替换",
            encoded.contains(AgentConversationCodec.REDACTED_ARGUMENTS_PLACEHOLDER),
        )
        assertTrue(encoded.contains("未写入持久会话"))
    }

    @Test
    fun clipboardAndContextResultsAreRedactedByName() {
        listOf("get_clipboard", "get_current_context").forEach { name ->
            val callId = "c1"
            val messages = listOf(
                AgentMessage.assistant(
                    toolCalls = listOf(
                        AgentModelClient.ToolCall(id = callId, name = name, argumentsJson = "{}"),
                    ),
                ),
                AgentMessage.ToolResult(
                    toolCallId = callId,
                    content = "SECRET_CLIPBOARD_PASSWORD_123",
                ),
            )
            val encoded = AgentConversationCodec.transcript(
                messages = messages,
                startIndex = 0,
                sensitiveToolCallIds = emptySet(),
            ).joinToString { it.content + it.toolCallsJson }
            assertFalse("$name 原始结果不得入历史: $encoded", encoded.contains("SECRET_CLIPBOARD"))
            assertTrue("$name 应脱敏为省略文案", encoded.contains("未写入持久会话"))
        }
    }
}
