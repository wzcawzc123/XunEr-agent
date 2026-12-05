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
 *  - source 用于区分来源（read_image / 将来的图片搜索等），卡片据此决定是否展示元信息；
 *  - visibility 决定这张图在对话里的**位置**：result 外露成图片卡片，debug 折叠进工作过程
 *    （展开仍能看到真图）。两种都落同一份缓存，不重复下载。
 */
@Immutable
@Serializable
internal data class ImageDisplayPayload(
    val version: Int = VERSION,
    val source: String = "",
    val images: List<Item> = emptyList(),
    val errorMessage: String? = null,
    /**
     * 展示位置（[VISIBILITY_RESULT] / [VISIBILITY_DEBUG]）。
     *
     * 以字符串而非 enum 落库：枚举反序列化遇到未知值会整体抛异常，
     * 而这里**必须**容忍未来版本写入的新值（未知值由 [visibility] 解析成 debug 保守处理），
     * 否则一张图的异常会让整条历史消息解码失败、卡片直接消失。
     *
     * 默认值是 result 并且**不能改**：5.12.x 及更早的 payload 没有该字段，
     * 当时只有用户可见的图才会生成 payload，因此旧记录一律是 result。
     */
    val visibility: String = VISIBILITY_RESULT,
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

    /** 解析后的展示位置；未知/空值按 debug 保守处理（宁可不外露，也不要凭空多出一张卡片）。 */
    val visibilityKind: ImageDisplayVisibility
        get() = ImageDisplayVisibility.parse(visibility)

    companion object {
        const val VERSION = 1

        /** 结果图：外露成对话里的图片卡片（可点开大图、可保存）。 */
        const val VISIBILITY_RESULT = "result"

        /** 调试图：折叠进工作过程，展开后仍能看到真图。 */
        const val VISIBILITY_DEBUG = "debug"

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
            }.getOrNull()
        }
    }
}

/**
 * 图片在对话里的展示位置。
 *
 * 判定只看 payload 自带的语义，不看工具名、不看命令行文本、不看用户措辞——
 * 那类启发式判定在 5.12.1 已被真机证明会误触发（用户话里出现「给我看」就强行发图）。
 */
internal enum class ImageDisplayVisibility {
    /** 结果图：对话里外露成图片卡片。 */
    Result,

    /** 调试图：折叠进工作过程，展开可见真图。 */
    Debug;

    companion object {
        fun parse(raw: String?): ImageDisplayVisibility = when (raw?.trim()?.lowercase()) {
            ImageDisplayPayload.VISIBILITY_RESULT -> Result
            // 含 null / 空串 / 未知新值：一律按调试图保守处理。
            else -> Debug
        }
    }
}
