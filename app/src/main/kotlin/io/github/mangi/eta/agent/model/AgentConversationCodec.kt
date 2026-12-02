package io.github.mangi.eta.agent.model

import java.io.InputStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AnthropicEphemeralState
import io.github.mangi.eta.agent.model.provider.gemini.GeminiEphemeralState
import io.github.mangi.eta.agent.model.provider.openai.ResponsesEphemeralState

/** Provider JSON 与 Eta 稳定会话 DTO 之间的转换；脱敏不改变普通文本与工具批次。 */
internal object AgentConversationCodec {

    private const val IMAGE_OMITTED_TEXT = "[图片观察已在当前回合使用，未写入持久会话]"
    private const val SENSITIVE_TOOL_OMITTED_TEXT =
        "[敏感工具参数与原始结果仅供当前回合使用，未写入持久会话]"

    /**
     * 敏感工具参数的占位形态：刻意不是合法 JSON。
     * 旧形态 {"redacted":true} 是合法 JSON，弱模型把它当成正确参数格式照抄
     * （上游 Issue #323 实锤），生成 {"redacted":"true"} 之类的重放；
     * 发给模型前 [normalizeRedactedToolCalls] 会把历史里的旧占位统一改写成这个形态。
     */
    const val REDACTED_ARGUMENTS_PLACEHOLDER = "[敏感参数未写入持久会话]"
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun encodeTranscriptForStorage(messages: List<AgentModelClient.ConversationMessage>): String =
        json.encodeToString(messages.map(::sanitizeMessage))

    fun encodeConversationCheckpoint(messages: List<AgentModelClient.ConversationMessage>): String =
        encodeTranscriptForStorage(messages)

    fun decodeTranscript(raw: String?): List<AgentModelClient.ConversationMessage> =
        if (raw.isNullOrBlank()) {
            emptyList()
        } else {
            json.decodeFromString<List<AgentModelClient.ConversationMessage>>(raw)
        }

    @OptIn(ExperimentalSerializationApi::class)
    fun decodeTranscript(input: InputStream): List<AgentModelClient.ConversationMessage> =
        json.decodeFromStream(input)

    fun toJsonObject(message: AgentModelClient.ConversationMessage): JSONObject =
        JSONObject()
            .put("role", message.role)
            .also { target ->
                if (message.messageId.isNotBlank()) target.put("_eta_message_id", message.messageId)
                if (message.contextSummary) target.put("_eta_context_summary", true)
                if (message.compactedUserTurns > 0) target.put("_eta_compacted_users", message.compactedUserTurns)
                if (message.summaryThroughUserTurn > 0) target.put("_eta_summary_through_user", message.summaryThroughUserTurn)
                if (message.compactionArchiveId.isNotBlank()) {
                    target.put("_eta_compaction_archive_id", message.compactionArchiveId)
                }
                when {
                    message.contentJson.isNotBlank() ->
                        target.put("content", JSONTokener(message.contentJson).nextValue())
                    else -> target.put("content", message.content)
                }
                if (message.toolCallId.isNotBlank()) {
                    target.put("tool_call_id", message.toolCallId)
                }
                if (message.reasoningContent.isNotBlank()) {
                    target.put("reasoning_content", message.reasoningContent)
                }
                if (message.toolCallsJson.isNotBlank()) {
                    target.put(
                        "tool_calls",
                        normalizeRedactedToolCalls(JSONTokener(message.toolCallsJson).nextValue()),
                    )
                }
            }

    fun fromJsonObject(message: JSONObject): AgentModelClient.ConversationMessage {
        val contentValue = message.opt("content")
        return AgentModelClient.ConversationMessage(
            messageId = message.optString("_eta_message_id"),
            role = message.optString("role"),
            contextSummary = message.optBoolean("_eta_context_summary"),
            compactedUserTurns = message.optInt("_eta_compacted_users"),
            summaryThroughUserTurn = message.optInt("_eta_summary_through_user"),
            compactionArchiveId = message.optString("_eta_compaction_archive_id"),
            content = (contentValue as? String).orEmpty(),
            contentJson = if (
                contentValue == null ||
                contentValue == JSONObject.NULL ||
                contentValue is String
            ) {
                ""
            } else {
                contentValue.toString()
            },
            toolCallId = message.optString("tool_call_id"),
            reasoningContent = message.optString("reasoning_content"),
            toolCallsJson = message.optJSONArray("tool_calls")?.toString().orEmpty(),
        )
    }

    fun userTextMessage(text: String): JSONObject =
        JSONObject()
            .put("role", "user")
            .put("content", text)

    fun userMessage(
        text: String,
        images: List<AgentModelClient.ModelImage>,
    ): JSONObject {
        if (images.isEmpty()) return userTextMessage(text)

        val content = JSONArray().put(
            JSONObject()
                .put("type", "text")
                .put("text", text)
        )
        images.forEach { image ->
            require(image.reference.isProviderImageReference()) {
                "模型图片尚未在 Agent Runtime 中物化"
            }
            content.put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", image.reference))
            )
        }
        return JSONObject()
            .put("role", "user")
            .put("content", content)
    }

    private fun String.isProviderImageReference(): Boolean =
        startsWith("https://", ignoreCase = true) ||
            startsWith("http://", ignoreCase = true) ||
            startsWith("data:image/", ignoreCase = true)

    fun assistantHistoryMessage(
        source: JSONObject,
        toolCalls: List<AgentModelClient.ToolCall>,
    ): JSONObject =
        JSONObject()
            .put("role", "assistant")
            .put("content", source.opt("content") ?: JSONObject.NULL)
            .also { message ->
                if (toolCalls.isNotEmpty()) {
                    message.put(
                        "tool_calls",
                        JSONArray().also { array ->
                            toolCalls.forEach { call -> array.put(call.toHistoryJson()) }
                        },
                    )
                }
                if (source.has("reasoning_content") && !source.isNull("reasoning_content")) {
                    message.put("reasoning_content", source.optString("reasoning_content"))
                }
                ResponsesEphemeralState.copyOutputItems(source, message)
                AnthropicEphemeralState.copyContentBlocks(source, message)
                GeminiEphemeralState.copyAssistantState(source, message)
            }

    fun toolResultMessage(
        toolCall: AgentModelClient.ToolCall,
        result: AgentModelClient.ToolResult,
    ): JSONObject =
        JSONObject()
            .put("role", "tool")
            .put("tool_call_id", toolCall.id)
            .put("content", result.content)

    fun parseToolCalls(message: JSONObject): List<AgentModelClient.ToolCall> {
        val rawCalls = message.optJSONArray("tool_calls") ?: return emptyList()
        val usedIds = mutableSetOf<String>()
        return buildList {
            for (index in 0 until rawCalls.length()) {
                val rawCall = rawCalls.optJSONObject(index) ?: JSONObject()
                val function = rawCall.optJSONObject("function")
                val arguments = function?.opt("arguments")
                val candidateId = rawCall.optString("id").ifBlank { "tool_call_$index" }
                val stableId = if (usedIds.add(candidateId)) {
                    candidateId
                } else {
                    generateSequence(1) { it + 1 }
                        .map { suffix -> "${candidateId}_$suffix" }
                        .first(usedIds::add)
                }
                add(
                    AgentModelClient.ToolCall(
                        id = stableId,
                        name = function?.optString("name")?.trim().orEmpty().ifBlank { "unknown_tool" },
                        argumentsJson = when (arguments) {
                            is JSONObject -> arguments.toString()
                            is String -> arguments.ifBlank { "{}" }
                            else -> "{}"
                        },
                    )
                )
            }
        }
    }

    private fun AgentModelClient.ToolCall.toHistoryJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", name)
                    .put("arguments", argumentsJson),
            )

    fun transcript(
        messages: JSONArray,
        startIndex: Int,
        sensitiveToolCallIds: Set<String> = emptySet(),
    ): List<AgentModelClient.ConversationMessage> {
        val redactedIds = sensitiveToolCallIds.toMutableSet()
        for (index in startIndex until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            parseToolCalls(message).filter { AgentSensitiveToolPolicy.isSensitive(it.name) }
                .forEach { redactedIds += it.id }
        }
        return buildList {
            for (index in startIndex until messages.length()) {
                messages.optJSONObject(index)
                    ?.let { redactSensitiveToolData(it, redactedIds) }
                    ?.let(::fromJsonObject)
                    ?.let(::sanitizeMessage)
                    ?.let(::add)
            }
        }
    }

    private val REJECTED_RESULT_CODES = setOf(
        "TRUNCATED_TOOL_CALL",
        "UNEXPECTED_TOOL_CALL",
        "TOOL_NOT_AVAILABLE",
        "TOOL_DISABLED",
        "INVALID_TOOL",
        "UNKNOWN_TOOL",
        "MEMORY_DISABLED",
        "REAL_MEMORY_READ_ONLY",
        "DEVICE_DIRECT_TOOLS_DISABLED",
        "DEVICE_SENSITIVE_READ_TOOLS_DISABLED",
        "DEVICE_SENSITIVE_ACTION_TOOLS_DISABLED",
        "ROOT_REQUIRED",
        "ROOT_UNAVAILABLE",
        "ROOT_EXECUTOR_CLOSED",
        "LSPOSED_REQUIRED",
        "DEVICE_UNSUPPORTED",
        "ACCESSIBILITY_UNAVAILABLE",
        "DISPLAY_UNAVAILABLE",
        "ENTRY_SURFACE_NOT_READY",
        "CALENDAR_PERMISSION_REQUIRED",
        "LOCATION_PERMISSION_REQUIRED",
        "NOTIFICATION_ACCESS_REQUIRED",
        "APP_USAGE_ACCESS_REQUIRED",
        "TERMINAL_TOOLS_DISABLED",
        "BROWSER_TOOLS_DISABLED",
        "TERMINAL_CLOSED",
        "UNKNOWN_MCP_TOOL",
        "MCP_EXECUTOR_CLOSED",
        "MCP_CALL_FAILED",
        "INVALID_TOOL_ARGUMENTS",
    )

    internal fun rejectedErrorCode(content: String): String? {
        val parsed = runCatching { JSONObject(content) }.getOrNull() ?: return null
        if (parsed.optBoolean("ok", true)) return null
        return parsed.optString("code").takeIf { it in REJECTED_RESULT_CODES }
    }

    private fun redactSensitiveToolData(
        source: JSONObject,
        sensitiveToolCallIds: Set<String>,
    ): JSONObject {
        if (sensitiveToolCallIds.isEmpty()) return source
        val copy = JSONObject(source.toString())
        if (
            copy.optString("role") == "tool" &&
            copy.optString("tool_call_id") in sensitiveToolCallIds
        ) {
            if (rejectedErrorCode(copy.optString("content")) == null) {
                copy.put("content", SENSITIVE_TOOL_OMITTED_TEXT)
            }
        }
        val calls = copy.optJSONArray("tool_calls") ?: return copy
        for (index in 0 until calls.length()) {
            val call = calls.optJSONObject(index) ?: continue
            if (call.optString("id") !in sensitiveToolCallIds) continue
            call.optJSONObject("function")
                ?.put("arguments", REDACTED_ARGUMENTS_PLACEHOLDER)
        }
        return copy
    }

    /**
     * 发给模型前把历史里的旧脱敏占位统一改写为 [REDACTED_ARGUMENTS_PLACEHOLDER]。
     *
     * 旧版本把脱敏参数写成 {"redacted":true} 合法 JSON 并随历史注入 prompt，
     * 弱模型会照抄该形状生成重放（上游 Issue #323）；这里在出口兜住所有旧形态，
     * 使脱敏占位永远不可能以参数格式出现在模型可见的请求里——旧会话 checkpoint 无需迁移。
     */
    private fun normalizeRedactedToolCalls(value: Any?): Any? {
        val calls = value as? JSONArray ?: return value
        for (index in 0 until calls.length()) {
            val call = calls.optJSONObject(index) ?: continue
            val function = call.optJSONObject("function") ?: continue
            if (isRedactedArgumentsValue(function.opt("arguments"))) {
                // 直接摘掉 arguments 键而不是换成占位文本：真机实测模型会连占位文本一起
                // 当模板复制（生成 {"arguments":"[敏感参数未写入持久会话]"}）——任何键值对
                // 都可能被模仿，只有「无参数记录」不会。
                function.remove("arguments")
            }
        }
        return calls
    }

    /** 占位判定：新纯文本占位 + 旧 JSON 占位三变体（{_redacted…} / {"redacted":任意值} / {_note,_fields}）。 */
    internal fun isRedactedArgumentsValue(value: Any?): Boolean {
        if (value is String && value == REDACTED_ARGUMENTS_PLACEHOLDER) return true
        return isLegacyRedactedArguments(value)
    }

    /** 旧占位形态判定：{_redacted…} / {"redacted":任意值} / {_note,_fields} 组合；新占位是纯文本不是 JSON，天然不命中。 */
    private fun isLegacyRedactedArguments(value: Any?): Boolean = when (value) {
        is JSONObject ->
            value.has("_redacted") ||
                (value.has("redacted") && value.length() == 1) ||
                (value.has("_note") && value.has("_fields"))
        is String -> {
            val parsed = runCatching { JSONObject(value) }.getOrNull()
            parsed != null && isLegacyRedactedArguments(parsed)
        }
        else -> false
    }

    /**
     * 从模型可见历史中成对摘除敏感工具调用（工具骨架 + 结果）。
     *
     * 只把参数换成占位不够：真机实测（2026-12-01）模型会连占位文本一起当参数模板复制
     * （生成 {"arguments":"[敏感参数未写入持久会话]"}），记忆写入再次失败。
     * 占位对隐私足够，对「防模仿」不够——必须让敏感工具的名字与参数在跨回合历史里完全不出现。
     * 当前回合内模型仍能看到原始调用（脱敏只影响持久化），「仅供当前回合使用」的语义由此成立。
     */
    fun pruneSensitiveToolCalls(
        history: List<AgentModelClient.ConversationMessage>,
    ): List<AgentModelClient.ConversationMessage> {
        val removedCallIds = mutableSetOf<String>()
        val kept = ArrayList<AgentModelClient.ConversationMessage>(history.size)
        for (message in history) {
            val toolCallsJson = message.toolCallsJson
            if (message.role == "assistant" && toolCallsJson.isNotBlank()) {
                val calls = runCatching { JSONArray(toolCallsJson) }.getOrNull()
                if (calls != null) {
                    val keptCalls = JSONArray()
                    var removedAny = false
                    for (index in 0 until calls.length()) {
                        val call = calls.optJSONObject(index) ?: continue
                        val function = call.optJSONObject("function")
                        val name = function?.optString("name").orEmpty()
                        // 双重判定：名单内工具（含 mcp_*）+ 已脱敏的 arguments 占位。
                        // 后者兜住动态敏感工具（如 set_device_state：执行路径标 ToolResult(sensitive=true)
                        // 但不在 AgentSensitiveToolPolicy 名单）——transcript 已脱敏，仅按名字判会残留骨架。
                        val arguments = function?.opt("arguments")
                        if (AgentSensitiveToolPolicy.isSensitive(name) || isRedactedArgumentsValue(arguments)) {
                            removedAny = true
                            call.optString("id").takeIf { it.isNotBlank() }?.let(removedCallIds::add)
                        } else {
                            keptCalls.put(call)
                        }
                    }
                    if (removedAny) {
                        if (keptCalls.length() == 0 && message.content.isBlank() && message.contentJson.isBlank()) {
                            continue
                        }
                        kept += message.copy(toolCallsJson = if (keptCalls.length() == 0) "" else keptCalls.toString())
                        continue
                    }
                }
            }
            if (message.role == "tool" && message.toolCallId in removedCallIds) {
                val code = rejectedErrorCode(message.content)
                if (code != null) {
                    kept += message.copy(
                        role = "assistant",
                        content = "[工具调用被拒：$code，请重新生成完整参数后重试]",
                        toolCallId = "",
                    )
                }
                continue
            }
            kept += message
        }
        return kept
    }

    /**
     * conversation_history 出口投影：敏感调用骨架不得在历史查询里重新暴露。
     *
     * 含敏感调用（名单工具或已脱敏占位参数）的 assistant 消息转为纯文字事件——
     * 消息条目数保持不变，分页 message_index / offset / query 续读不受影响；
     * 结果消息的 content 在 transcript 脱敏后本就是省略文案，无需再投影。
     */
    fun projectForHistoryRead(
        message: AgentModelClient.ConversationMessage,
    ): AgentModelClient.ConversationMessage {
        if (message.role == "assistant" && message.toolCallsJson.isNotBlank()) {
            val calls = runCatching { JSONArray(message.toolCallsJson) }.getOrNull()
            if (calls != null) {
                val kept = JSONArray()
                var removedAny = false
                for (index in 0 until calls.length()) {
                    val call = calls.optJSONObject(index) ?: continue
                    val function = call.optJSONObject("function")
                    val name = function?.optString("name").orEmpty()
                    if (AgentSensitiveToolPolicy.isSensitive(name) ||
                        isRedactedArgumentsValue(function?.opt("arguments"))
                    ) {
                        removedAny = true
                    } else {
                        kept.put(call)
                    }
                }
                if (removedAny) {
                    if (kept.length() == 0) {
                        return if (message.content.isNotBlank() || message.contentJson.isNotBlank()) {
                            message.copy(toolCallsJson = "")
                        } else {
                            message.copy(
                                content = "[敏感工具调用已省略，可重新调用工具]",
                                contentJson = "",
                                toolCallsJson = "",
                                reasoningContent = "",
                            )
                        }
                    }
                    return message.copy(toolCallsJson = kept.toString())
                }
            }
        }
        return message
    }

    fun durableMessage(message: JSONObject): AgentModelClient.ConversationMessage =
        sanitizeMessage(fromJsonObject(message))

    fun encodedSize(messages: List<AgentModelClient.ConversationMessage>): Int =
        json.encodeToString(messages).length

    private fun sanitizeMessage(
        message: AgentModelClient.ConversationMessage,
    ): AgentModelClient.ConversationMessage =
        message.copy(
            role = message.role,
            content = message.content,
            contentJson = sanitizeContentJson(message.contentJson),
            toolCallId = message.toolCallId,
            reasoningContent = message.reasoningContent,
            toolCallsJson = sanitizeToolCallsJson(message.toolCallsJson),
        )

    /** 防止生图工具调用误传内联 data URL 或原始本地文件路径落入持久 transcript。 */
    private fun sanitizeToolCallsJson(raw: String): String {
        if (raw.isBlank() || !raw.contains("generate_image")) return raw
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return raw
        var modified = false
        for (index in 0 until array.length()) {
            val call = array.optJSONObject(index) ?: continue
            val fn = call.optJSONObject("function") ?: continue
            if (fn.optString("name") != "generate_image") continue
            val argsRaw = fn.optString("arguments")
            val args = runCatching { JSONObject(argsRaw) }.getOrNull() ?: continue
            val refs = args.optJSONArray("reference_images") ?: continue
            val sanitizedRefs = JSONArray()
            var refsChanged = false
            for (i in 0 until refs.length()) {
                val item = refs.optString(i).trim()
                val safe = when {
                    item.startsWith("data:", ignoreCase = true) -> {
                        refsChanged = true
                        "<redacted_inline_image>"
                    }
                    item.startsWith("/") || item.startsWith("file://", ignoreCase = true) -> {
                        refsChanged = true
                        "<redacted_local_path>"
                    }
                    else -> item
                }
                sanitizedRefs.put(safe)
            }
            if (refsChanged) {
                args.put("reference_images", sanitizedRefs)
                fn.put("arguments", args.toString())
                modified = true
            }
        }
        return if (modified) array.toString() else raw
    }

    private fun sanitizeContentJson(raw: String): String {
        if (raw.isBlank()) return ""
        val content = runCatching { JSONTokener(raw).nextValue() }.getOrNull()
        val sanitized = when (content) {
            is JSONArray -> sanitizeContentArray(content)
            is JSONObject -> sanitizeContentObject(content)
            else -> return ""
        }
        return sanitized.toString()
    }

    private fun sanitizeContentArray(source: JSONArray): JSONArray {
        val target = JSONArray()
        var omittedImage = false
        for (index in 0 until source.length()) {
            val item = source.optJSONObject(index) ?: continue
            if (item.optString("type") in setOf("image_url", "input_image", "image") || item.has("source")) {
                omittedImage = true
                continue
            }
            target.put(sanitizeContentObject(item))
        }
        if (omittedImage) {
            target.put(JSONObject().put("type", "text").put("text", IMAGE_OMITTED_TEXT))
        }
        return target
    }

    private fun sanitizeContentObject(source: JSONObject): JSONObject =
        JSONObject(source.toString()).also { target ->
            target.remove("image_url")
            target.remove("source")
            if (target.has("text")) {
                target.put("text", target.optString("text"))
            }
        }

}
