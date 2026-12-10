/*
 * AdultEmbed：可播放的影片源。
 *
 * 接口：GET https://adultembed.com/api/v1/search
 * 无需 key，服务端缓存 10 分钟，官方称无配额。
 *
 * ⚠️ 参数名是 `query`，不是 `q`（2026-12-08 实测）：
 *    传 `q=sister` 会被**静默忽略**，返回默认最新列表（与关键词无关）；
 *    传 `query=sister` 才真的过滤（total 1687，结果含 Step Sister）。
 *    这个错误不报错、不返回 400，只能靠对比 total 发现——所以写死在常量里并加测试。
 *
 * 安全要点：
 *  - base URL 硬编码，schema 里没有 url 参数，模型无法改指向；
 *  - 播放页按**路径**白名单：只接受 /player/embed/{纯数字}/，
 *    否则卡片会变成站内任意跳转（如 /logout）。
 *  - 优先用 API 返回的 embed.url（pornalizer.app），实测与 adultembed.com 同页；
 *    两者都过白名单，拼装地址只作为兜底。
 */
package io.github.mangi.eta.agent.web

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal object AdultEmbedSource : HavenSource {
    override val id = "adultembed"
    override val displayName = "AdultEmbed"
    override val playable = true

    internal const val HOST = "adultembed.com"

    /** API 返回的 embed.url 落在这个域；实测与 adultembed.com 的播放页同内容。 */
    internal const val PLAYER_HOST = "pornalizer.app"

    private const val BASE = "https://adultembed.com/api/v1/"

    /** 服务端实测支持到 100（传 100 返回 100 条），超过不报错但没必要。 */
    internal const val MAX_PER_PAGE = 100
    internal const val MAX_PAGE = 500

    /** 搜索结果里播放页路径的合法形态。 */
    private val playerPath = Regex("^/player/embed/(\\d{1,20})/?$")

    /**
     * 响应是否可信：未截断且终态主机仍是本源的 API 主机。
     *
     * 传输层会手动跟随重定向且不限制目标主机/协议（见 [isFromHost]），
     * 所以「base URL 硬编码」不等于请求不会跑偏，这里自己确认终态。
     */
    internal fun isTrustworthy(response: WebHttpResponse): Boolean =
        response.isTrustworthyFrom(HOST)

    // ── 可单测的纯函数 ────────────────────────────────────────────────────

    /**
     * 播放页白名单。
     *
     * **必须按路径校验，不能只认主机名**：同一主机下有 /logout、/settings 等路径，
     * 只校验 host 等于把「API 给什么就跳什么」的任意跳转面留着。
     * 两个主机都放行（adultembed.com 与 pornalizer.app 是同一播放器的两个入口）。
     */
    internal fun safePlayerUrl(raw: String?): String {
        val url = HavenSearch.publicHttps(raw) ?: return ""
        val host = url.host.lowercase()
        if (host != HOST && host != PLAYER_HOST) return ""
        if (!playerPath.matches(url.encodedPath)) return ""
        // 命中白名单后丢掉 query 与 fragment：路径已经锁死，参数只会带来
        // 站内开放跳转（?redirect=…）与追踪参数。
        return url.newBuilder().query(null).fragment(null).build().toString()
    }

    /** 由 id 现拼播放地址；id 非纯数字时不拼，避免把任意值塞进路径。 */
    internal fun playerUrlOf(id: String): String? =
        id.takeIf { it.isNotEmpty() && it.length <= 20 && it.all(Char::isDigit) }
            ?.let { "https://$HOST/player/embed/$it/" }

    /**
     * 拼搜索地址。
     *
     * `query` 是硬编码的正确参数名；`per_page` 上限按服务端实测值收在 100。
     * 不传 sort——默认 newest，与用户预期一致；传错反而会静默回默认。
     */
    internal fun buildUrl(query: String, page: Int, perPage: Int): HttpUrl? =
        BASE.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("search")
            ?.addQueryParameter("query", query)
            ?.addQueryParameter("page", page.coerceIn(1, MAX_PAGE).toString())
            ?.addQueryParameter("per_page", perPage.coerceIn(1, MAX_PER_PAGE).toString())
            ?.build()

    /** 解析一页；坏 JSON 返回 null（调用方归 unavailable，不是 empty）。 */
    internal fun parse(body: String): HavenSourceResult? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val results = root.optJSONArray("results") ?: return null
        val items = ArrayList<HavenItem>(results.length())
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            val id = item.opt("id")?.toString()?.trim().orEmpty()
            if (id.isEmpty() || !id.all(Char::isDigit)) continue
            // 优先用 API 给的 embed.url（过白名单），拿不到才用 id 拼。
            val target = safePlayerUrl(item.optJSONObject("embed")?.optString("url").orEmpty())
                .ifEmpty { playerUrlOf(id).orEmpty() }
            items += HavenItem(
                slug = id,
                title = item.optString("title").trim().take(200),
                posterUrl = posterOf(item),
                url = target,
                sourceId = "adultembed",
                sourceName = displayName,
                durationSeconds = item.optDouble("duration_seconds", 0.0).toInt().coerceAtLeast(0),
                performers = performersOf(item),
                studio = item.optJSONObject("studio")?.optString("name").orEmpty().trim().take(80),
                playable = true,
                viewCount = item.optJSONObject("stats")?.optInt("views", 0) ?: 0,
                likeCount = item.optJSONObject("stats")?.optInt("likes", 0) ?: 0,
            )
        }
        val currentPage = root.optInt("page", 1)
        val pages = root.optInt("pages", 0)
        return HavenSourceResult(
            items = items,
            status = if (items.isEmpty()) HavenStatus.EMPTY else HavenStatus.OK,
            hasNextPage = pages > 0 && currentPage < pages,
        )
    }

    /**
     * 封面优先级：thumbnail（自家 CDN，WebP，实测可达）→ poster（theporndb，分辨率更高）。
     * 两者都过白名单；都不合规时返回空串，卡片显示占位图标。
     */
    private fun posterOf(item: JSONObject): String {
        val thumbnail = HavenSearch.safePosterUrl(item.optString("thumbnail"))
        if (thumbnail.isNotEmpty()) return thumbnail
        return HavenSearch.safePosterUrl(item.optString("poster"))
    }

    private fun performersOf(item: JSONObject): List<String> {
        val array = item.optJSONArray("performers") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val name = array.optJSONObject(index)?.optString("name").orEmpty().trim()
                if (name.isNotEmpty()) add(name)
            }
        }.take(3)
    }

    // ── 执行 ──────────────────────────────────────────────────────────────

    override fun search(
        query: String,
        page: Int,
        perPage: Int,
        transport: WebHttpTransport,
    ): HavenSourceResult {
        val url = buildUrl(query, page, perPage)
            ?: return HavenSourceResult(status = HavenStatus.UNAVAILABLE)
        val response = transport.get(url.toString(), MAX_RESPONSE_BYTES)
        if (response.status != 200) {
            // 404 对 AdultEmbed 来说不是「没结果」而是端点没了，归 unavailable 更准确。
            return HavenSourceResult(
                status = if (response.status == 404) HavenStatus.UNAVAILABLE else HavenStatus.FAILED,
            )
        }
        // 截断或终态主机跑偏（上游重定向）都归 unavailable：结构不可信，不能当 JSON 解析。
        if (!isTrustworthy(response)) return HavenSourceResult(status = HavenStatus.UNAVAILABLE)
        return parse(String(response.bytes, Charsets.UTF_8))
            ?: HavenSourceResult(status = HavenStatus.UNAVAILABLE)
    }

    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
}
