/*
 * HentaiHaven 源：保留但不进 auto。
 *
 * 现状（2026-12-08 实测）：`haven.reyamika.eu.cc` 的 /api/health、/api/search 全部 404，
 * 根路径 403——整个服务已下线。保留下这个实现是为了**地址恢复后不用改代码**：
 * 只要把 [BASE_URL] 换成新地址，其余逻辑原样可用。
 *
 * 刻意排除在 auto 主流程之外：它现在必失败，放进 auto 会让「前两个源都空」的情况
 * 每次多等一次超时。用户显式传 source=haven 时才查询。
 *
 * 它是唯一带中文站的源（.xxx 与 .com 共用 slug），卡片上的「中 / EN」按钮只对它显示。
 */
package io.github.mangi.eta.agent.web

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal object HentaiHavenSource : HavenSource {
    override val id = "haven"
    override val displayName = "HentaiHaven"
    override val playable = true

    /** 换域名只需要改这一行。 */
    internal const val BASE_URL = "https://haven.reyamika.eu.cc"

    private const val MAX_PAGE = 200
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

    /**
     * 响应是否可信：未截断且终态主机仍是 [BASE_URL] 的主机。
     *
     * 主机从 [BASE_URL] 推导，所以「换域名只改那一行」依然成立。
     * 传输层会手动跟随重定向且不限制目标主机/协议（见 [isFromHost]），这里自己确认终态。
     */
    internal fun isTrustworthy(response: WebHttpResponse): Boolean {
        val host = BASE_URL.toHttpUrlOrNull()?.host ?: return false
        return response.isTrustworthyFrom(host)
    }

    internal fun buildUrl(query: String, page: Int, perPage: Int): HttpUrl? =
        BASE_URL.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/search")
            ?.addQueryParameter("q", query)
            ?.addQueryParameter("page", page.coerceIn(1, MAX_PAGE).toString())
            ?.addQueryParameter("pages", "1")
            ?.build()

    /** 解析一页。该接口没有 per_page（固定 40 条/页），所以 perPage 只用于截断。 */
    internal fun parse(body: String, perPage: Int): HavenSourceResult? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val array = root.optJSONArray("items") ?: return null
        val items = ArrayList<HavenItem>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val slug = item.optString("slug").trim()
            if (!HavenSearch.isSlug(slug)) continue
            items += HavenItem(
                slug = slug,
                title = item.optString("title").trim(),
                posterUrl = HavenSearch.safePosterUrl(item.optString("posterUrl")),
                url = HavenSearch.safeVideoUrl(item.optString("url")),
                sourceId = "haven",
                sourceName = displayName,
                playable = true,
            )
        }
        val trimmed = items.take(perPage)
        return HavenSourceResult(
            items = trimmed,
            status = if (trimmed.isEmpty()) HavenStatus.EMPTY else HavenStatus.OK,
            hasNextPage = root.optBoolean("hasNextPage", false),
        )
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
        if (response.status != 200) {
            return HavenSourceResult(
                status = when (response.status) {
                    404 -> HavenStatus.UNAVAILABLE
                    else -> HavenStatus.FAILED
                },
            )
        }
        // 截断或终态主机跑偏（上游重定向）都归 unavailable：结构不可信，不能当 JSON 解析。
        if (!isTrustworthy(response)) return HavenSourceResult(status = HavenStatus.UNAVAILABLE)
        return parse(String(response.bytes, Charsets.UTF_8), perPage)
            ?: HavenSourceResult(status = HavenStatus.UNAVAILABLE)
    }
}
