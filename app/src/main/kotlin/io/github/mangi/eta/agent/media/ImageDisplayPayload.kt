package io.github.mangi.eta.agent.media

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 通过既有的 `ToolActivityMessageUi.command` / `AgentEvent.ToolFinished.command` 通道传输的
 * 图片展示负载。与 `GeneratedImageActivityPayload` 同一通道、零协议破坏、零数据库迁移，
 * 区别是本负载面向「工具读取/生成并要呈现给用户」的图片（如 read_image）。
 *
 * 设计约束：
 *  - 只存**已落盘的持久路径**，不存 base64 —— base64 会撑爆 DB 的 content 列；
 *  - 模型上下文（messages）不包含本负载 —— 图片对模型只在读取那一轮可见，之后不再重复计费；
 *  - source 用于区分来源（read_image / 将来的图片搜索等），卡片据此决定是否展示元信息。
 */
@Immutable
@Serializable
internal data class ImageDisplayPayload(
    val version: Int = VERSION,
    val source: String = "",
    val images: List<Item> = emptyList(),
    val errorMessage: String? = null,
    /**
     * 是否外露成对话里的图片卡片。
     *
     * 记录与展示是两件事：每次读图都留一条负载（工具块里能展开看到读了什么），
     * 但只有模型判断「这张图要给人看」时才置 true 出卡片。
     *
     * 默认 true 且不能改：本字段加入之前的负载全部由 show_to_user=true 生成，
     * 它们本来就该显示成卡片。
     */
    val card: Boolean = true,
) {
    @Immutable
    @Serializable
    data class Item(
        val id: String,
        val filePath: String,
        val mimeType: String = "image/png",
        val width: Int = 0,
        val height: Int = 0,
    )

    fun encode(): String = json.encodeToString(this)

    companion object {
        const val VERSION = 1

        /**
         * 允许产生本负载的工具名；负载的 [source] 必须与之一致。
         *
         * `command` 通道是**所有工具共用**的（终端工具的 command 由模型自由填写），
         * 只靠 JSON 形状无法区分「真读图负载」与「模型伪造的同形状 JSON」，
         * 所以解码后再按来源收一道：来源不在本集合内的负载一律丢弃。
         */
        internal val TOOL_NAMES = setOf("read_image", "read_images")

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /**
         * 解码展示负载。只接受以 `{` 开头的 JSON，避免把人类可读的命令摘要
         * （如「查看图片」）误当成 payload。
         */
        fun decode(raw: String?): ImageDisplayPayload? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{")) return null
            // 只接受本协议序列化的负载（encodeDefaults 恒写 version/source 键），
            // 拒绝「恰好含 images 数组的任意 JSON」，防止其它工具的命令被误认成图片负载。
            if (!trimmed.contains("\"version\"") || !trimmed.contains("\"source\"")) return null
            return runCatching {
                json.decodeFromString<ImageDisplayPayload>(trimmed)
            }.getOrNull()?.takeIf { it.source in TOOL_NAMES }
        }
    }
}
