/*
 * 基于 Mangi-11/Eta（GPL-3.0）扩展
 * 作者：是你吗薰儿
 */
package io.github.mangi.eta.agent.web

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/**
 * Eporner 源：综合成人站里的「动画 / 里番」子集，**可播放**。
 *
 * 为什么需要它：现有两源都不覆盖动漫——AdultEmbed 的 hentai 分类只有 27~46 条且全是真人内容，
 * Perverzija 是真人资料库；Haven 系列已下线且域名易主。
 *
 * 实测（2026-12-09）：
 *  - `GET /api/v2/video/search/?query=&format=json&per_page=&page=` 无需 key，返回 JSON；
 *  - **必须走代理**：直连 `http=000`（本机 shell 实测），App 侧走系统代理能否通**需真机确认**；
 *  - ⚠️ **空 `query` 会返回全库**（`total_count: 100000`），所以空词必须硬拒——
 *    与 AdultEmbed「`q` 会被静默忽略」是同一类坑；
 *  - 越界页返回 **200 + `count:0`**（不是 400），归 empty；
 *  - `page=0` 静默当第 1 页，客户端自己 coerce；
 *  - `tags=` 参数不可用（传了返回全库 460 万条）；负向标签只支持一个（`-amateur` 有效，
 *    叠加两个以上直接返回 0 条），所以净化只能客户端做；
 *  - 抽样 100 条：约 40~48% 同时带真人关键词（amateur / homemade / cosplay / pov …），
 *    即「标题带 hentai 的真人片」——这就是必须过滤的原因；
 *  - 封面只有 `medium` 一档（427×240），主机固定 `static-ca-cdn.eporner.com`；
 *  - `embed` 字段直接给播放页 `https://www.eporner.com/embed/<id>/`，实测 200。
 */
internal object EpornerSource : HavenSource {
    override val id = "eporner"
    override val displayName = "Eporner"
    override val playable = true

    internal const val HOST = "www.eporner.com"
    internal const val THUMB_HOST = "static-ca-cdn.eporner.com"

    private const val BASE = "https://www.eporner.com/api/v2/video/search/"

    internal const val MAX_PER_PAGE = 100
    internal const val MAX_PAGE = 500
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

    /** 播放页路径白名单：只接受 `/embed/{字母数字 id}/`。 */
    private val playerPath = Regex("^/embed/[A-Za-z0-9]{6,20}/?$")

    /** 视频 id 形态（实测 11 位字母数字，如 `r0AzcOLp7TO`）。 */
    private val idPattern = Regex("^[A-Za-z0-9]{6,20}$")

    /**
     * 真人内容关键词：命中即丢弃。
     *
     * 抽样实测约 40~48% 的结果同时带这些词（标题带 hentai 的真人片 / cosplay 剧情）。
     * 服务端负向标签不可靠（叠加两个以上直接返回 0 条），所以只能在客户端按 `keywords` 过滤。
     * AI 生成动画**保留**（用户没有要求排除）。
     */
    internal val LIVE_ACTION_KEYWORDS = setOf(
        "amateur", "homemade", "real life", "reality", "cosplay", "pov", "onlyfans", "brazzers",
    )

    /**
     * 拼搜索地址。**空 query 返回 null**：服务端对空词会返回全库最新列表，
     * 那不是「搜索结果」，必须在这里拦掉。
     */
    internal fun buildUrl(query: String, page: Int, perPage: Int): HttpUrl? {
        if (query.isBlank()) return null
        return BASE.toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("query", query)
            ?.addQueryParameter("format", "json")
            ?.addQueryParameter("per_page", perPage.coerceIn(1, MAX_PER_PAGE).toString())
            ?.addQueryParameter("page", page.coerceIn(1, MAX_PAGE).toString())
            ?.build()
    }

    /** 响应是否可信：未截断且终态主机仍是 www.eporner.com。 */
    internal fun isTrustworthy(response: WebHttpResponse): Boolean =
        response.isTrustworthyFrom(HOST)

    /** 播放页白名单：主机 + **路径**双重校验（同主机下其它路径一律拒绝）。 */
    internal fun safePlayerUrl(raw: String?): String {
        val url = HavenSearch.publicHttps(raw) ?: return ""
        if (!url.host.equals(HOST, ignoreCase = true)) return ""
        if (!playerPath.matches(url.encodedPath)) return ""
        // 命中白名单后丢掉 query 与 fragment：路径已锁死，参数只会带来开放跳转与追踪参数。
        return url.newBuilder().query(null).fragment(null).build().toString()
    }

    /** 封面只接受自家图床主机。 */
    internal fun safeThumbUrl(raw: String?): String {
        val url = HavenSearch.publicHttps(raw) ?: return ""
        return if (url.host.equals(THUMB_HOST, ignoreCase = true)) url.toString() else ""
    }

    /** 关键词里是否带真人内容标记。 */
    internal fun isLiveAction(keywords: String): Boolean {
        if (keywords.isBlank()) return false
        val lower = keywords.lowercase()
        return LIVE_ACTION_KEYWORDS.any { keyword ->
            // 按「整词」匹配，避免 "pov" 命中 "površina" 之类的误伤
            Regex("(^|[^a-z])" + Regex.escape(keyword) + "([^a-z]|$)").containsMatchIn(lower)
        }
    }

    /** 解析一页；`videos` 缺失或不是数组返回 null（当归 unavailable）。 */
    internal fun parse(body: String, perPage: Int): HavenSourceResult? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val videos = root.optJSONArray("videos") ?: return null
        val items = ArrayList<HavenItem>()
        var dropped = 0
        for (index in 0 until videos.length()) {
            if (items.size >= perPage) break
            val video = videos.optJSONObject(index) ?: continue
            val videoId = video.optString("id").trim()
            if (!idPattern.matches(videoId)) continue
            if (isLiveAction(video.optString("keywords").orEmpty())) {
                dropped += 1
                continue
            }
            // 拿不到合规播放页的条目直接跳过：点不进去的卡片没有意义。
            val target = safePlayerUrl(video.optString("embed"))
            if (target.isEmpty()) continue
            items += HavenItem(
                slug = videoId,
                title = video.optString("title").trim().take(200),
                posterUrl = safeThumbUrl(thumbOf(video)),
                url = target,
                sourceId = id,
                sourceName = displayName,
                durationSeconds = video.optInt("length_sec", 0).coerceAtLeast(0),
                performers = emptyList(),
                studio = "",
                playable = true,
                viewCount = video.optInt("views", 0).coerceAtLeast(0),
                // rate 是 0~5 的评分，不是点赞数，不能塞进 likeCount。
                likeCount = 0,
            )
        }
        val page = root.optInt("page", 1)
        val totalPages = root.optInt("total_pages", 0)
        return HavenSourceResult(
            items = items,
            status = if (items.isEmpty()) HavenStatus.EMPTY else HavenStatus.OK,
            hasNextPage = totalPages > 0 && page < totalPages,
            droppedCount = dropped,
        )
    }

    /** 封面优先级：default_thumb → thumbs[0]。都过白名单。 */
    private fun thumbOf(video: JSONObject): String? {
        video.optJSONObject("default_thumb")?.optString("src")?.takeIf { it.isNotBlank() }?.let { return it }
        val thumbs = video.optJSONArray("thumbs") ?: return null
        for (index in 0 until thumbs.length()) {
            thumbs.optJSONObject(index)?.optString("src")?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    override fun search(
        query: String,
        page: Int,
        perPage: Int,
        transport: WebHttpTransport,
    ): HavenSourceResult {
        val url = buildUrl(query, page, perPage)
            ?: return HavenSourceResult(status = HavenStatus.UNAVAILABLE)
        val response = transport.get(url.toString(), MAX_RESPONSE_BYTES)
        if (response.status != 200) return HavenSourceResult(status = HavenStatus.FAILED)
        // 截断或终态主机跑偏（上游重定向）都归 unavailable：结构不可信，不能当 JSON 解析。
        if (!isTrustworthy(response)) return HavenSourceResult(status = HavenStatus.UNAVAILABLE)
        return parse(String(response.bytes, Charsets.UTF_8), perPage)
            ?: HavenSourceResult(status = HavenStatus.UNAVAILABLE)
    }
}
