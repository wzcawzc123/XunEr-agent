package io.github.mangi.eta.agent.tool.chat

import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationHistoryToolTest {
    @Test fun sensitiveCallSkeletonIsHiddenFromHistoryRead() {
        // memory_write、MCP、动态敏感工具（set_device_state）的调用骨架都不得在历史查询里重新暴露。
        listOf("memory_write", "mcp_a93c2124_mt_file_read", "set_device_state").forEach { name ->
            val assistant = AgentModelClient.ConversationMessage("assistant", "", toolCallsJson =
                """[{"id":"call-1","type":"function","function":{"name":"$name","arguments":"[敏感参数未写入持久会话]"}}]""")
            val result = JSONObject(ConversationHistoryTool { listOf(assistant) }
                .execute(AgentModelClient.ToolCall("c", "conversation_history", "{}")).content)
            val text = result.getJSONArray("entries").getJSONObject(0).getString("text")
            assertFalse("$name 的调用骨架不得暴露：$text", text.contains("tool_calls"))
            assertFalse("$name 的占位参数不得暴露：$text", text.contains("敏感参数未写入"))
            assertTrue("$name 应转为文字事件：$text", text.contains("敏感工具调用已省略"))
        }
    }

    @Test fun mixedCallsKeepOnlyNonSensitiveSkeleton() {
        val assistant = AgentModelClient.ConversationMessage("assistant", "", toolCallsJson =
            """[{"id":"a1","type":"function","function":{"name":"memory_write","arguments":"[敏感参数未写入持久会话]"}},{"id":"a2","type":"function","function":{"name":"web_search","arguments":"{\"query\":\"x\"}"}}]""")
        val result = JSONObject(ConversationHistoryTool { listOf(assistant) }
            .execute(AgentModelClient.ToolCall("c", "conversation_history", "{}")).content)
        val text = result.getJSONArray("entries").getJSONObject(0).getString("text")
        assertTrue("非敏感调用保留：$text", text.contains("web_search"))
        assertFalse("敏感调用不保留：$text", text.contains("memory_write"))
    }

    @Test fun historyProjectionKeepsMessageIndicesStable() {
        // 投影只转文字事件、不删消息：message_index 与分页续读不受影响。
        val messages = listOf(
            AgentModelClient.ConversationMessage("user", "问题"),
            AgentModelClient.ConversationMessage("assistant", "", toolCallsJson =
                """[{"id":"a1","type":"function","function":{"name":"memory_write","arguments":"[敏感参数未写入持久会话]"}}]"""),
            AgentModelClient.ConversationMessage("tool", "[敏感工具参数与原始结果仅供当前回合使用，未写入持久会话]", toolCallId = "a1"),
            AgentModelClient.ConversationMessage("assistant", "答复"),
        )
        val tool = ConversationHistoryTool { messages }
        val result = JSONObject(tool.execute(AgentModelClient.ToolCall("c", "conversation_history", "{}")).content)
        val entries = result.getJSONArray("entries")
        assertEquals("消息条目数不变", 4, entries.length())
        assertEquals(3, entries.getJSONObject(3).getInt("message_index"))
        assertTrue(entries.getJSONObject(2).getString("text").contains("tool"))
    }

    @Test fun searchCannotFindRedactedSensitiveArguments() {
        // query 检索不得命中已被脱敏的敏感参数（投影后文本里不存在原文）。
        val assistant = AgentModelClient.ConversationMessage("assistant", "", toolCallsJson =
            """[{"id":"a1","type":"function","function":{"name":"memory_write","arguments":"[敏感参数未写入持久会话]"}}]""")
        val result = JSONObject(ConversationHistoryTool { listOf(assistant) }
            .execute(AgentModelClient.ToolCall("c", "conversation_history", """{"query":"敏感参数"}""")).content)
        assertEquals(0, result.getJSONArray("entries").length())
    }


    @Test fun pagesReconstructEveryCharacterOfLargeMessage() {
        val message = AgentModelClient.ConversationMessage("assistant", "事实😀".repeat(15_000))
        var loads = 0
        val tool = ConversationHistoryTool { loads++; listOf(message) }
        val rebuilt = StringBuilder()
        var index = 0
        var offset = 0
        do {
            val result = JSONObject(tool.execute(AgentModelClient.ToolCall("call", "conversation_history",
                JSONObject().put("message_index", index).put("offset", offset).put("max_chars", 8000).toString())).content)
            val entries = result.getJSONArray("entries")
            for (i in 0 until entries.length()) rebuilt.append(entries.getJSONObject(i).getString("text"))
            index = result.getInt("next_message_index")
            offset = result.getInt("next_offset")
        } while (result.getBoolean("has_more"))
        assertEquals(AgentConversationCodec.toHistoryEntryJson(message).toString(), rebuilt.toString())
        assertEquals(1, loads)
    }

    @Test fun searchReturnsOnlyMatchingCurrentSessionMessages() {
        val tool = ConversationHistoryTool { listOf(
            AgentModelClient.ConversationMessage("user", "旧请求"),
            AgentModelClient.ConversationMessage("tool", "关键标识 FileABC"),
        ) }
        val result = JSONObject(tool.execute(AgentModelClient.ToolCall("c", "conversation_history", """{"query":"fileabc"}""")).content)
        assertEquals(1, result.getJSONArray("entries").length())
        assertEquals(1, result.getJSONArray("entries").getJSONObject(0).getInt("message_index"))
    }

    @Test fun searchInLargeMessageReturnsFocusedSnippetAndCanBeExpandedByIndex() {
        val largeContent = "无关日志。".repeat(3_600) + "目标标识 PACKAGE_XYZ_123 与错误码 E42" + "后续日志。".repeat(2_000)
        val message = AgentModelClient.ConversationMessage("tool", largeContent, toolCallId = "call_large")
        val tool = ConversationHistoryTool { listOf(message) }

        val searchResult = JSONObject(
            tool.execute(
                AgentModelClient.ToolCall("search", "conversation_history", """{"query":"PACKAGE_XYZ_123"}"""),
            ).content,
        )
        val entries = searchResult.getJSONArray("entries")
        assertEquals(1, entries.length())
        val entry = entries.getJSONObject(0)
        assertEquals(0, entry.getInt("message_index"))
        assertTrue(entry.getBoolean("snippet"))
        assertFalse(entry.getBoolean("complete"))
        assertTrue(entry.getInt("offset") > 0)
        assertTrue(entry.getString("text").contains("PACKAGE_XYZ_123"))
        assertTrue(entry.getString("text").length <= 1_200)
        assertEquals(AgentConversationCodec.toHistoryEntryJson(message).toString().length, entry.getInt("total_chars"))

        val expanded = JSONObject(
            tool.execute(
                AgentModelClient.ToolCall(
                    "expand",
                    "conversation_history",
                    JSONObject().put("message_index", 0).put("offset", entry.getInt("offset")).put("max_chars", 2_000).toString(),
                ),
            ).content,
        )
        assertTrue(expanded.getJSONArray("entries").getJSONObject(0).getString("text").contains("PACKAGE_XYZ_123"))
    }

    @Test fun searchAcrossMultipleLargeMessagesReturnsMultipleMatchingSnippets() {
        val messages = (0 until 3).map { index ->
            AgentModelClient.ConversationMessage(
                role = "tool",
                content = "前缀数据".repeat(2_500) + "HIT_MARKER_$index" + "后缀数据".repeat(500),
                toolCallId = "call_$index",
            )
        }
        val tool = ConversationHistoryTool { messages }
        val result = JSONObject(
            tool.execute(AgentModelClient.ToolCall("s", "conversation_history", """{"query":"HIT_MARKER_"}""")).content,
        )
        val entries = result.getJSONArray("entries")
        assertEquals(3, entries.length())
        assertEquals(listOf(0, 1, 2), (0 until entries.length()).map { entries.getJSONObject(it).getInt("message_index") })
        (0 until entries.length()).forEach { idx ->
            assertTrue(entries.getJSONObject(idx).getString("text").contains("HIT_MARKER_$idx"))
        }
    }
}
