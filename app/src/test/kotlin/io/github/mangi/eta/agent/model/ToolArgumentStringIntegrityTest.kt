package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具参数字符串完整性：参数从 Provider 归一化后的 argumentsJson 经
 * [AgentConversationCodec.parseToolCalls] 进入 ToolCall DTO、再被 JSONObject 解析读取，
 * 各类字符串字段必须逐字节保真（上游 Issue #352 参数被清空/变形的回归网）。
 */
class ToolArgumentStringIntegrityTest {

    /** 特殊字符串：反斜杠、引号、换行、制表、中文、emoji、转义序列字面量、类 JSON 文本。 */
    private val tricky = "C:\\Users\\薰儿 \"引号\" \n换行\t制表 😀 \u005cu4e2d\u005cu6587 {\"inner\":\"值\"} <parameter x>"

    private fun roundTripField(name: String, key: String, value: String): String {
        val arguments = JSONObject().put(key, value)
        val callsJson = JSONArray().put(
            JSONObject().put("id", "c1").put("type", "function")
                .put("function", JSONObject().put("name", name).put("arguments", arguments.toString())),
        ).toString()
        val call = AgentConversationCodec.parseToolCallsJson(callsJson).single()
        return JSONObject(call.argumentsJson).getString(key)
    }

    @Test fun terminalCommandSurvivesRoundTrip() {
        assertEquals(tricky, roundTripField("terminal", "command", tricky))
    }

    @Test fun readFilePathSurvivesRoundTrip() {
        assertEquals(tricky, roundTripField("read_file", "path", tricky))
    }

    @Test fun writeFilePathSurvivesRoundTrip() {
        assertEquals(tricky, roundTripField("write_file", "path", tricky))
        assertEquals(tricky, roundTripField("write_file", "content", tricky))
    }

    @Test fun launchAppPackageNameSurvivesRoundTrip() {
        assertEquals(tricky, roundTripField("launch_app", "package_name", tricky))
    }

    @Test fun scheduledTasksActionSurvivesRoundTrip() {
        assertEquals("list", roundTripField("scheduled_tasks", "action", "list"))
        assertEquals(tricky, roundTripField("scheduled_tasks", "prompt", tricky))
    }

    @Test fun editTextFieldsSurviveRoundTrip() {
        assertEquals(tricky, roundTripField("edit_file", "old_text", tricky))
        assertEquals(tricky, roundTripField("edit_file", "new_text", tricky))
    }

    @Test fun mcpToolArgumentsSurviveRoundTrip() {
        assertEquals(tricky, roundTripField("mcp_a93c2124_mt_file_edit_text", "writeText", tricky))
    }

    @Test fun memoryWriteModeAndRevisionSurviveRoundTrip() {
        val revision = "a".repeat(64)
        assertEquals("replace_text", roundTripField("memory_write", "mode", "replace_text"))
        assertEquals(revision, roundTripField("memory_write", "revision", revision))
        assertEquals(tricky, roundTripField("memory_write", "new_text", tricky))
    }

    @Test fun emptyArgumentsObjectIsNotTreatedAsMissing() {
        // 空参数工具：{} 保真、不被误判为缺参/敏感占位。
        val message = JSONObject().put("tool_calls", JSONArray().put(
            JSONObject().put("id", "c1").put("type", "function")
                .put("function", JSONObject().put("name", "device_status").put("arguments", "{}")),
        ))
        val call = AgentConversationCodec.parseToolCallsJson(message.getJSONArray("tool_calls").toString()).single()
        val parsed = JSONObject(call.argumentsJson)
        assertEquals(0, parsed.length())
        assertTrue("空对象不是脱敏占位", !AgentConversationCodec.isRedactedArgumentsValue(parsed))
    }
}
