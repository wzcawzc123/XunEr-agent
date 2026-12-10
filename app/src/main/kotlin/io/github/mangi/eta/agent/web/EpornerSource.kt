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
 *    叠加两个以上直接返回 0 条）——服务端做不了净化；
 *  - **`keywords` 无法可靠区分动画与真人**（2026-12-09 抽 100 条实测）：
 *    `amateur` / `homemade` 各出现 31%，但明显是动画的条目（`Exclusive AI Animation`、
 *    `Epic Hentai 3D`、`Yoiruchi Hentai`、`Anime Hindi`）也带着它们；`cosplay` 11% 命中的
 *    全是游戏/动漫角色的 3D 动画。首版按这些词过滤，真机验证时第一页 6 条被全部判掉、整页返回空。
 *    **按用户决定（2026-12-10）：不做任何内容过滤，全部返回**；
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

    /**
     * 会话级最小请求间隔。
     *
     * 对方 API 文档写明「没有固定配额，但危害服务的流量会被限制或封禁」，而我们此前完全
     * 依赖「模型别滥调」——模型连续翻页时没有任何节流。这里自己先守住 1 秒间隔：
     * 单次调用本来就要等网络，1 秒对用户无感，但能避免被判成有害流量。
     */
    private const val MIN_REQUEST_INTERVAL_MS = 1_000L
    private val lastRequestAt = java.util.concurrent.atomic.AtomicLong(0L)

    /** 距上次请求不足最小间隔就补足等待；被中断时按用户取消上抛。 */
    private fun throttle() {
        val last = lastRequestAt.get()
        val wait = MIN_REQUEST_INTERVAL_MS - (System.currentTimeMillis() - last)
        if (last != 0L && wait > 0) {
            try {
                Thread.sleep(wait)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw WebRequestException("WEB_CANCELLED", "影片检索已取消")
            }
        }
        lastRequestAt.set(System.currentTimeMillis())
    }

    /** 播放页路径白名单：只接受 `/embed/{字母数字 id}/`。 */
    private val playerPath = Regex("^/embed/[A-Za-z0-9]{6,20}/?$")

    /** 视频 id 形态（实测 11 位字母数字，如 `r0AzcOLp7TO`）。 */
    private val idPattern = Regex("^[A-Za-z0-9]{6,20}$")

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

    /** 解析一页；`videos` 缺失或不是数组返回 null（当归 unavailable）。 */
    internal fun parse(body: String, perPage: Int): HavenSourceResult? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val videos = root.optJSONArray("videos") ?: return null
        val items = ArrayList<HavenItem>()
        for (index in 0 until videos.length()) {
            if (items.size >= perPage) break
            val video = videos.optJSONObject(index) ?: continue
            val videoId = video.optString("id").trim()
            if (!idPattern.matches(videoId)) continue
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
        throttle()
        val response = transport.get(url.toString(), MAX_RESPONSE_BYTES)
        if (response.status != 200) return HavenSourceResult(status = HavenStatus.FAILED)
        // 截断或终态主机跑偏（上游重定向）都归 unavailable：结构不可信，不能当 JSON 解析。
        if (!isTrustworthy(response)) return HavenSourceResult(status = HavenStatus.UNAVAILABLE)
        return parse(String(response.bytes, Charsets.UTF_8), perPage)
            ?: HavenSourceResult(status = HavenStatus.UNAVAILABLE)
    }
}
