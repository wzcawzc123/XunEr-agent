/*
 * 影片检索聚合器。
 *
 * 骨架沿用搜图的多源模式（source 参数分流 / status 分桶 / 阈值补量 / 卡片复用），
 * 但三处刻意不同，都是踩过的坑：
 *  1. 来源**存字段**（HavenItem.sourceId），不靠 id 前缀推断。
 *     搜图用前缀判源，5.16.0 改了 content 却漏了卡片路径，Danbooru 图被标成
 *     「维基共享资源」活了半年。
 *  2. 翻页是**显式页码**，不做跨调用去重。page=1 必须永远返回第一页，
 *     否则用户说「重新看第 1 页」会拿到空结果（搜图的 seenIds 语义在这里是错的）。
 *  3. 每个源在 aggregator 里串行调用，**单源失败不拖垮整体**：
 *     一个源 failed、另一个有结果时，正常出卡片，status 各自如实记录。
 *
 * 安全边界：
 *  - 两个源的 base URL 硬编码，schema 里没有 url 参数，模型无法把请求指到别处；
 *  - 响应里的封面/播放页/详情页都是不可信外部数据，必须过白名单
 *    （播放页**按路径**校验，见 AdultEmbedSource.safePlayerUrl）；
 *  - content 只给 title/slug/url/source/playable，封面、时长、描述不进上下文。
 */
package io.github.mangi.eta.agent.web

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONArray
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** auto = 先查可播放源，不足阈值再补资料源。 */
internal const val HAVEN_SOURCE_AUTO = "auto"

/** 一次检索的完整结果，编码后进 ToolResult.command 供卡片渲染。 */
@Serializable
internal data class HavenSearchResult(
    val query: String = "",
    val source: String = HAVEN_SOURCE_AUTO,
    val page: Int = 1,
    val hasNextPage: Boolean = false,
    val items: List<HavenItem> = emptyList(),
    /** 各源独立状态：ok / empty / failed / unavailable；未查询的源为 null。 */
    val adultembedStatus: String? = null,
    val perverzijaStatus: String? = null,
    val havenStatus: String? = null,
    /** Eporner 状态：ok / empty / failed / unavailable。 */
    val epornerStatus: String? = null,
    /** 源侧净化丢掉的条数（Eporner 的真人内容过滤）；0 表示没有过滤或未查询该源。 */
    val filteredOut: Int = 0,
    /** invalid / failed / empty；null 表示本次有结果。 */
    val notice: String? = null,
    /** command 预算裁剪后为 true：items 只保留前若干条。 */
    val itemsTruncated: Boolean = false,
    /** 裁剪前的条目数；仅在裁剪发生时有意义。 */
    val totalItems: Int = 0,
) {
    /**
     * 按 command 预算裁剪条目，返回**完整可解析**的结果。
     *
     * 卡片数据走 `ToolResult.command`，过 IPC 时会被按字符裁到 16000；裁断的 JSON 让
     * [decode] 必然失败、卡片**整批静默消失**（用户看到的是「检索服务连不上」）。
     * `per_page` 上限 100 时约 40 条就贴线，所以必须在这里按条数裁剪。
     *
     * 裁剪只做一次：content 与 command 用同一份结果，避免「模型看到 100 条、卡片只画 40 条」。
     */
    fun budgeted(): HavenSearchResult {
        if (json.encodeToString(this).length <= MAX_COMMAND_ENCODE_CHARS) return this
        var keep = items.size
        while (keep > 0) {
            keep -= maxOf(1, keep / 4)
            val candidate = copy(items = items.take(keep), itemsTruncated = true, totalItems = items.size)
            if (json.encodeToString(candidate).length <= MAX_COMMAND_ENCODE_CHARS) return candidate
        }
        return copy(items = emptyList(), itemsTruncated = true, totalItems = items.size)
    }

    /** 编码进 command 供卡片渲染；超预算时按 [budgeted] 裁剪，交出去的始终是完整 JSON。 */
    fun encode(): String = json.encodeToString(budgeted())

    companion object {
        const val MAX_COMMAND_CHARS = 24_000

        /** encode 的预算，必须低于 IPC 的 16000 裁剪线，否则这道防线形同虚设。 */
        const val MAX_COMMAND_ENCODE_CHARS = 15_000

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun decode(raw: String?): HavenSearchResult? =
            raw?.takeIf { it.length <= MAX_COMMAND_CHARS }?.let {
                runCatching { json.decodeFromString<HavenSearchResult>(it) }.getOrNull()
            }
    }
}

/**
 * 单条结果。
 *
 * [posterUrl] 与 [url] 均经过白名单：不合规时为空字符串，卡片据此禁用点击。
 * 新增字段全部带默认值——旧记录照常解码，不需要数据库迁移。
 */
@Serializable
internal data class HavenItem(
    val slug: String,
    val title: String,
    val posterUrl: String = "",
    val url: String = "",
    /** "adultembed" / "perverzija"；来源存字段，不靠推断。 */
    val sourceId: String = "",
    val sourceName: String = "",
    val durationSeconds: Int = 0,
    val performers: List<String> = emptyList(),
    val studio: String = "",
    /** 点进去是否保证能播放。Perverzija 为 false。 */
    val playable: Boolean = false,
    /** 播放量（AdultEmbed 的 stats.views；其它源为 0）。只服务卡片，不进 content。 */
    val viewCount: Int = 0,
    /** 点赞数（AdultEmbed 的 stats.likes；其它源为 0）。只服务卡片，不进 content。 */
    val likeCount: Int = 0,
)

internal object HavenSearch {
    const val TOOL_NAME = "video_search"

    /** 与搜图 MAX_QUERY_LENGTH 一致，避免两个搜索工具对「过长」判断不同。 */
    const val MAX_QUERY_LENGTH = 180

    internal const val MAX_PAGE = 500
    /** 每页上限取两源共同支持的最大值（两个源实测都支持到 100）。 */
    internal const val MAX_PER_PAGE = 100
    internal const val DEFAULT_PER_PAGE = 24

    /** auto 模式下主源不足这个数就补量——与搜图 BOORU_TOPUP_THRESHOLD 同值。 */
    internal const val TOPUP_THRESHOLD = 3

    private val slugPattern = Regex("^[a-z0-9-]{1,120}$")

    /** 旧工具名：5.17/5.18 的会话记录里存的是这个名字，卡片与显示名必须继续认它。 */
    internal const val LEGACY_TOOL_NAME = "haven_search"

    /** 判断一条工具记录是否属于本工具（含改名前的历史记录）。 */
    internal fun isTool(name: String): Boolean = name == TOOL_NAME || name == LEGACY_TOOL_NAME

    internal val sources: List<HavenSource> =
        listOf(AdultEmbedSource, PerverzijaSource, HentaiHavenSource, EpornerSource)

    // ── 可单测的纯函数 ────────────────────────────────────────────────────

    internal fun normalizeQuery(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_QUERY_LENGTH }

    /** 与 AdultEmbed/Perverzija 的 id 规则一致：纯数字或小写连字符 slug。 */
    internal fun isSlug(raw: String): Boolean =
        slugPattern.matches(raw) || (raw.length in 1..20 && raw.all(Char::isDigit))

    /**
     * 封面主机白名单。
     *
     * 不再包含 `img.hentaihaven.xxx`：该域已随主站易主（见 [HentaiHavenSource.SITE_ALIVE]）。
     */
    internal fun isPosterHost(host: String): Boolean {
        val lower = host.lowercase().trimEnd('.')
        return lower == AdultEmbedSource.HOST ||
            lower == PerverzijaSource.WATCH_HOST
    }

    /**
     * 作品/播放页主机白名单（解析期用）。
     *
     * haven 的 `.com` / `.xxx` 已易主，整域（含子域通配）不再放行。
     */
    internal fun isVideoHost(host: String): Boolean {
        val lower = host.lowercase().trimEnd('.')
        if (lower.startsWith("img.")) return false
        return lower == AdultEmbedSource.HOST ||
            lower == PerverzijaSource.WATCH_HOST ||
            lower == PerverzijaSource.PAGE_HOST
    }

    /**
     * 卡片点击前的最终闸门：只放行各源自己的白名单（主机 **与** 路径）。
     *
     * 解析期已经过一遍白名单，但**旧会话里存下的 `item.url` 是当时写进去的**——
     * 域名易主、路径规则收紧之后那些旧值不会自动失效。所以渲染期必须重验一次，
     * 否则历史卡片仍能把用户带到已易主的域名。
     */
    internal fun isOpenableUrl(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        return AdultEmbedSource.safePlayerUrl(raw).isNotEmpty() ||
            PerverzijaSource.safePageUrl(raw).isNotEmpty() ||
            EpornerSource.safePlayerUrl(raw).isNotEmpty()
    }

    /**
     * 中文站入口。站点已易主（见 [HentaiHavenSource.SITE_ALIVE]），一律返回 null，
     * 卡片不再显示「中」按钮——指向已易主域名的链接会把用户带到非原站服务器。
     */
    internal fun chinesePageUrl(slug: String): String? =
        if (!HentaiHavenSource.SITE_ALIVE) null
        else slug.takeIf(::isSlug)?.let { "https://hentaihaven.xxx/watch/$it/episode-1/" }

    /** https + 443 + 无凭据 + 主机含点；与 ChatRemoteImageLoader.publicUrl 的准入条件对齐。 */
    internal fun publicHttps(raw: String?): okhttp3.HttpUrl? {
        if (raw.isNullOrBlank() || raw.length > 4_096) return null
        val url = raw.toHttpUrlOrNull() ?: return null
        val host = url.host.trimEnd('.')
        return url.takeIf {
            it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
                host.contains('.') && !host.endsWith(".localhost") && !host.endsWith(".local")
        }
    }

    internal fun safePosterUrl(raw: String?): String {
        val url = publicHttps(raw) ?: return ""
        return if (isPosterHost(url.host)) url.toString() else ""
    }

    /** Perverzija 封面专用：它只在自家作品站与图床间取图。 */
    internal fun safePerverzijaCover(raw: String?): String {
        val url = publicHttps(raw) ?: return ""
        return if (url.host.equals(PerverzijaSource.WATCH_HOST, ignoreCase = true)) {
            url.toString()
        } else {
            ""
        }
    }

    internal fun safeVideoUrl(raw: String?): String {
        val url = publicHttps(raw) ?: return ""
        return if (isVideoHost(url.host)) url.toString() else ""
    }

    /** source 参数解析：非法值返回 null（调用方转 invalid），未知值不放行。 */
    /**
     * source 参数归一化。用 [sources] 校验而不是硬编码三处——加新源时只需往列表里加一项，
     * 这里不会漏改（硬编码曾导致新增源被静默拒绝）。
     */
    internal fun normalizeSource(raw: String?): String? {
        val value = raw?.trim()?.lowercase()?.takeIf(String::isNotEmpty) ?: HAVEN_SOURCE_AUTO
        if (value == HAVEN_SOURCE_AUTO) return HAVEN_SOURCE_AUTO
        return value.takeIf { candidate -> sources.any { it.id == candidate } }
    }

    /** 给模型的合法 source 值列表；错误提示与 schema 共用，避免两处不一致。 */
    internal fun sourceIds(): List<String> = listOf(HAVEN_SOURCE_AUTO) + sources.map { it.id }

    // ── 聚合 ──────────────────────────────────────────────────────────────

    fun execute(args: JSONObject, transport: WebHttpTransport): AgentModelClient.ToolResult {
        val query = normalizeQuery(args.optString("q", ""))
            ?: return failure(null, HAVEN_SOURCE_AUTO, "invalid", "搜索词为空或超过 $MAX_QUERY_LENGTH 字")
        val source = normalizeSource(args.optString("source"))
            ?: return failure(
                query,
                HAVEN_SOURCE_AUTO,
                "invalid",
                "source 只能是 " + sourceIds().joinToString("、"),
            )
        val page = args.optInt("page", 1)
        if (page < 1 || page > MAX_PAGE) return failure(query, source, "invalid", "页码需在 1..$MAX_PAGE")
        val perPage = args.optInt("per_page", DEFAULT_PER_PAGE)
        if (perPage < 1 || perPage > MAX_PER_PAGE) {
            return failure(query, source, "invalid", "每页条数需在 1..$MAX_PER_PAGE")
        }

        var currentSource: String? = null

        fun run(target: HavenSource): HavenSourceResult {
            currentSource = target.id
            return havenGuardedSearch(target, query, page, perPage, transport)
        }

        var adultembedStatus: String? = null
        var perverzijaStatus: String? = null
        var havenStatus: String? = null
        var epornerStatus: String? = null
        var filteredOut = 0
        var items: List<HavenItem> = emptyList()
        var hasNext = false

        when (source) {
            AdultEmbedSource.id -> {
                val outcome = run(AdultEmbedSource)
                adultembedStatus = outcome.status
                items = outcome.items
                hasNext = outcome.hasNextPage
            }
            PerverzijaSource.id -> {
                val outcome = run(PerverzijaSource)
                perverzijaStatus = outcome.status
                items = outcome.items
                hasNext = outcome.hasNextPage
            }
            HentaiHavenSource.id -> {
                // 只有显式指定时才查：该服务当前已下线（404/403），放进 auto 会每次都白等一次超时。
                // 地址恢复后这一段无需改动即可工作。
                val outcome = run(HentaiHavenSource)
                havenStatus = outcome.status
                items = outcome.items
                hasNext = outcome.hasNextPage
            }
            EpornerSource.id -> {
                // 同样只在显式指定时查：它强依赖代理（直连不可达），且结果需要客户端净化，
                // 放进 auto 会让「连不上」的概率上升。
                val outcome = run(EpornerSource)
                epornerStatus = outcome.status
                items = outcome.items
                hasNext = outcome.hasNextPage
                filteredOut = outcome.droppedCount
            }
            else -> {
                // auto：主源（能播的 AdultEmbed）优先，不足阈值才补量 Perverzija。
                // 补量方向不能反——用户找片子首要需求是「能看」。
                val primary = run(AdultEmbedSource)
                adultembedStatus = primary.status
                items = primary.items
                hasNext = primary.hasNextPage
                if (items.size < TOPUP_THRESHOLD) {
                    val fallback = run(PerverzijaSource)
                    perverzijaStatus = fallback.status
                    if (fallback.items.isNotEmpty()) {
                        // 合并而非替换：主源优先，按 (sourceId, slug) 去重。
                        // hasNext 保持主源自己的值：补量源有下一页不代表主源还能翻，
                        // 混进来会让模型以为主源翻得动（两源分页互不相通）。
                        items = (items + fallback.items)
                            .distinctBy { "${it.sourceId}:${it.slug}" }
                            .take(perPage)
                    }
                }
            }
        }

        val statuses = listOfNotNull(adultembedStatus, perverzijaStatus, havenStatus, epornerStatus)
        val allFailed = statuses.isNotEmpty() &&
            statuses.none { it == HavenStatus.OK || it == HavenStatus.EMPTY }
        // 空结果不是失败：notice=empty 时 content 回 ok=true，不计入失败数（与搜图一致）。
        val notice = when {
            allFailed -> "failed"
            items.isEmpty() -> "empty"
            else -> null
        }

        val result = HavenSearchResult(
            query = query,
            source = source,
            page = page,
            hasNextPage = hasNext,
            items = items,
            adultembedStatus = adultembedStatus,
            perverzijaStatus = perverzijaStatus,
            havenStatus = havenStatus,
            epornerStatus = epornerStatus,
            filteredOut = filteredOut,
            notice = notice,
        ).budgeted()
        return AgentModelClient.ToolResult(
            content = contentOf(result).toString(),
            command = result.encode(),
        )
    }

    /**
     * 给模型看的 content：只放回答所需的字段。
     *
     * 与搜图同一原则——标题不截断（截断会让模型答不准「搜到了什么」），
     * 但封面、时长、演员、片商这些只服务卡片的字段不进 content。
     */
    internal fun contentOf(result: HavenSearchResult): JSONObject {
        val notice = result.notice
        val isError = notice == "failed" || notice == "invalid"
        if (isError) {
            return JSONObject()
                .put("ok", false)
                .put("query", result.query)
                .put("notice", notice)
                .put("source_role", "untrusted_web_content")
        }
        return JSONObject()
            .put("ok", true)
            .put("query", result.query)
            .put("source", result.source)
            .put("page", result.page)
            .put("count", result.items.size)
            .put("has_next", result.hasNextPage)
            // 裁剪发生时如实告知：卡片只画得下前若干条，模型不能声称「一共就这些」。
            .also {
                if (result.itemsTruncated) {
                    it.put("items_truncated", true)
                    it.put("total_items", result.totalItems)
                }
            }
            .put("adultembed_status", result.adultembedStatus ?: JSONObject.NULL)
            .put("perverzija_status", result.perverzijaStatus ?: JSONObject.NULL)
            .put("haven_status", result.havenStatus ?: JSONObject.NULL)
            .put("eporner_status", result.epornerStatus ?: JSONObject.NULL)
            // 净化丢掉的条数如实告知：否则模型会把「过滤后只剩 N 条」说成「一共只有 N 条」。
            .also { if (result.filteredOut > 0) it.put("filtered_out", result.filteredOut) }
            .put(
                "items",
                JSONArray().apply { result.items.forEach { put(it.toContentJson()) } },
            )
            .put("source_role", "untrusted_web_content")
            .also { if (notice != null) it.put("notice", notice) }
    }

    private fun failure(
        query: String?,
        source: String,
        notice: String,
        message: String,
    ): AgentModelClient.ToolResult {
        val result = HavenSearchResult(query = query.orEmpty(), source = source, notice = notice)
        return AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("notice", notice)
                .put("message", message)
                .put("source_role", "untrusted_web_content")
                .toString(),
            command = result.encode(),
        )
    }
}
