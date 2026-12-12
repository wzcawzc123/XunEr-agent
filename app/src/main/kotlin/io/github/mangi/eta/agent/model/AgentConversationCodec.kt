package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import java.io.InputStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 运行时强类型 `AgentMessage` 与稳定持久化 `ConversationMessage` 之间的边界编解码器。
 *
 * 持久层保持既有序列化字段兼容，运行期回放载荷、签名、瞬态屏幕文本与内联图片绝不写入持久记录。
 */
internal object AgentConversationCodec {
    const val IMAGE_OMITTED_TEXT = "[图片观察已在当前回合使用，未写入持久会话]"

    /** 敏感工具参数的占位形态：刻意不是合法 JSON。 */
    const val REDACTED_ARGUMENTS_PLACEHOLDER = "[敏感参数未写入持久会话]"
    const val SENSITIVE_TOOL_OMITTED_TEXT =
        "[敏感工具参数与原始结果仅供当前回合使用，未写入持久会话]"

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

    fun encodedSize(messages: List<AgentModelClient.ConversationMessage>): Int =
        json.encodeToString(messages).length

    fun toAgentMessage(message: AgentModelClient.ConversationMessage): AgentMessage? =
        when (message.role.trim()) {
            "system", "developer" -> AgentMessage.System(
                content = extractPlainText(message),
                messageId = message.messageId,
            )
            "user" -> {
                val parsedParts = parseUserContentParts(message)
                AgentMessage.User(
                    parts = parsedParts,
                    messageId = message.messageId,
                    structuredContent = message.contentJson.isNotBlank(),
                )
            }
            "assistant" -> {
                val blocks = buildList {
                    if (message.reasoningContent.isNotBlank()) {
                        add(AgentAssistantBlock.Thinking(thinking = message.reasoningContent))
                    }
                    val visibleText = extractPlainText(message)
                    if (visibleText.isNotEmpty()) {
                        add(AgentAssistantBlock.Text(text = visibleText))
                    }
                    parseToolCallsJson(message.toolCallsJson).forEach { call ->
                        add(
                            AgentAssistantBlock.ToolCall(
                                id = call.id,
                                name = call.name,
                                argumentsJson = call.argumentsJson,
                            ),
                        )
                    }
                }
                val summaryMeta = if (
                    message.contextSummary ||
                    message.compactedUserTurns > 0 ||
                    message.summaryThroughUserTurn > 0 ||
                    message.compactionArchiveId.isNotBlank()
                ) {
                    AgentCompactionSummaryMeta(
                        archiveId = message.compactionArchiveId,
                        compactedUserTurns = message.compactedUserTurns,
                        summaryThroughUserTurn = message.summaryThroughUserTurn,
                    )
                } else {
                    null
                }
                AgentMessage.Assistant(
                    blocks = blocks,
                    messageId = message.messageId,
                    summaryMeta = summaryMeta,
                )
            }
            "tool" -> AgentMessage.ToolResult(
                toolCallId = message.toolCallId,
                content = extractPlainText(message),
                messageId = message.messageId,
            )
            else -> null
        }

    fun toConversationMessage(message: AgentMessage): AgentModelClient.ConversationMessage =
        when (message) {
            is AgentMessage.System -> AgentModelClient.ConversationMessage(
                role = "system",
                content = message.content,
                messageId = message.messageId,
            )
            is AgentMessage.User -> {
                if (!message.usesStructuredWireContent) {
                    AgentModelClient.ConversationMessage(
                        role = "user",
                        content = message.plainText(),
                        messageId = message.messageId,
                    )
                } else {
                    val contentArray = JSONArray()
                    var omittedImage = false
                    message.parts.forEach { part ->
                        when (part) {
                            is AgentUserContentPart.Text -> contentArray.put(
                                JSONObject().put("type", "text").put("text", part.text),
                            )
                            is AgentUserContentPart.Image -> omittedImage = true
                        }
                    }
                    if (omittedImage) {
                        contentArray.put(JSONObject().put("type", "text").put("text", IMAGE_OMITTED_TEXT))
                    }
                    AgentModelClient.ConversationMessage(
                        role = "user",
                        content = "",
                        contentJson = contentArray.toString(),
                        messageId = message.messageId,
                    )
                }
            }
            is AgentMessage.Assistant -> {
                val calls = message.toolCalls
                val toolCallsJson = if (calls.isEmpty()) {
                    ""
                } else {
                    JSONArray().also { array ->
                        calls.forEach { call -> array.put(call.toHistoryJson()) }
                    }.toString()
                }
                val summary = message.summaryMeta
                AgentModelClient.ConversationMessage(
                    role = "assistant",
                    content = message.textContent,
                    reasoningContent = message.reasoningContent,
                    toolCallsJson = sanitizeToolCallsJson(toolCallsJson),
                    contextSummary = summary != null,
                    compactedUserTurns = summary?.compactedUserTurns ?: 0,
                    summaryThroughUserTurn = summary?.summaryThroughUserTurn ?: 0,
                    compactionArchiveId = summary?.archiveId.orEmpty(),
                    messageId = message.messageId,
                )
            }
            is AgentMessage.ToolResult -> AgentModelClient.ConversationMessage(
                role = "tool",
                content = message.content,
                toolCallId = message.toolCallId,
                messageId = message.messageId,
            )
        }

    fun durableMessage(message: AgentMessage): AgentModelClient.ConversationMessage =
        sanitizeMessage(toConversationMessage(message))

    fun transcript(
        messages: List<AgentMessage>,
        startIndex: Int = 0,
        sensitiveToolCallIds: Set<String> = emptySet(),
    ): List<AgentModelClient.ConversationMessage> {
        if (startIndex >= messages.size) return emptyList()
        val redactedIds = sensitiveToolCallIds.toMutableSet()
        for (index in startIndex until messages.size) {
            val assistant = messages[index] as? AgentMessage.Assistant ?: continue
            assistant.toolCalls
                .filter { AgentSensitiveToolPolicy.isSensitive(it.name) }
                .forEach { redactedIds += it.id }
        }
        return buildList {
            for (index in startIndex until messages.size) {
                val redacted = redactSensitiveToolData(messages[index], redactedIds)
                add(durableMessage(redacted))
            }
        }
    }

    /** 供 `read_history` 检索与隔离摘要展示的标准会话条目 JSON，不含内部私有键。 */
    fun toHistoryEntryJson(message: AgentModelClient.ConversationMessage): JSONObject =
        JSONObject()
            .put("role", message.role)
            .also { target ->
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
                    // 出口兜底：旧脱敏占位必须在这里统一摘掉，否则会以参数格式进模型可见请求，
                    // 弱模型照着这个形状生成重放（上游 Issue #323）。这个调用点在 6.2.0 重放时丢过一次。
                    target.put(
                        "tool_calls",
                        normalizeRedactedToolCalls(JSONTokener(message.toolCallsJson).nextValue()),
                    )
                }
            }

    fun parseToolCallsJson(raw: String): List<AgentModelClient.ToolCall> {
        if (raw.isBlank()) return emptyList()
        val rawCalls = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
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
                    ),
                )
            }
        }
    }

    private fun redactSensitiveToolData(
        source: AgentMessage,
        sensitiveToolCallIds: Set<String>,
    ): AgentMessage {
        if (sensitiveToolCallIds.isEmpty()) return source
        return when (source) {
            is AgentMessage.ToolResult ->
                if (source.toolCallId in sensitiveToolCallIds) {
                    if (rejectedErrorCode(source.content) != null) {
                        // 被拒调用保留错误码与 message 供排障；只有成功结果才整体省略。
                        // 少了这个分支，pruneSensitiveToolCalls 就永远拿不到 code，
                        // 「上次被拒、错误码为何」这条跨回合提示会彻底消失（6.2.0 重放时丢过一次）。
                        source.copy(images = emptyList())
                    } else {
                        source.copy(content = SENSITIVE_TOOL_OMITTED_TEXT, images = emptyList())
                    }
                } else {
                    source
                }
            is AgentMessage.Assistant -> {
                var changed = false
                val blocks = source.blocks.map { block ->
                    if (block is AgentAssistantBlock.ToolCall && block.id in sensitiveToolCallIds) {
                        changed = true
                        block.copy(argumentsJson = JSONObject().put("redacted", true).toString())
                    } else {
                        block
                    }
                }
                if (changed) source.copy(blocks = blocks) else source
            }
            is AgentMessage.System,
            is AgentMessage.User,
            -> source
        }
    }

    private fun extractPlainText(message: AgentModelClient.ConversationMessage): String {
        if (message.contentJson.isBlank()) return message.content
        val parsed = runCatching { JSONTokener(message.contentJson).nextValue() }.getOrNull()
        return when (parsed) {
            is JSONArray -> buildString {
                for (index in 0 until parsed.length()) {
                    val item = parsed.optJSONObject(index) ?: continue
                    if (item.optString("type") in setOf("text", "input_text")) {
                        if (isNotEmpty()) append('\n')
                        append(item.optString("text"))
                    }
                }
            }
            is JSONObject -> parsed.optString("text", message.content)
            is String -> parsed
            else -> message.content
        }
    }

    private fun parseUserContentParts(
        message: AgentModelClient.ConversationMessage,
    ): List<AgentUserContentPart> {
        if (message.contentJson.isBlank()) {
            return listOf(AgentUserContentPart.Text(message.content))
        }
        val parsed = runCatching { JSONTokener(message.contentJson).nextValue() }.getOrNull()
        if (parsed !is JSONArray) {
            return listOf(AgentUserContentPart.Text(extractPlainText(message)))
        }
        val parts = buildList {
            for (index in 0 until parsed.length()) {
                val item = parsed.optJSONObject(index) ?: continue
                when (item.optString("type")) {
                    "text", "input_text" -> add(AgentUserContentPart.Text(item.optString("text")))
                    "image_url", "input_image" -> {
                        val url = item.optJSONObject("image_url")?.optString("url")
                            ?: item.optString("image_url")
                        if (url.isNotBlank()) {
                            add(AgentUserContentPart.Image(reference = url))
                        }
                    }
                }
            }
        }
        return parts.ifEmpty { listOf(AgentUserContentPart.Text("")) }
    }

    private fun AgentModelClient.ToolCall.toHistoryJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", name)
                    // 旧占位形态（{"redacted":true} 等）统一归一为新纯文本占位：
                    // 弱模型会照抄 JSON 形状当参数模板（上游 Issue #323）。
                    .put(
                        "arguments",
                        if (isRedactedArgumentsValue(runCatching { JSONTokener(argumentsJson).nextValue() }.getOrNull())) {
                            REDACTED_ARGUMENTS_PLACEHOLDER
                        } else {
                            argumentsJson
                        },
                    ),
            )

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

    /**
     * 发给模型前把历史里的旧脱敏占位统一改写为 [REDACTED_ARGUMENTS_PLACEHOLDER]。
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
    internal fun pruneSensitiveToolCalls(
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
        JSONObject().also { target ->
            for (key in source.keys()) {
                if (key == "image_url" || key == "source") continue
                target.put(key, if (key == "text") source.optString("text") else source.get(key))
            }
        }
}
