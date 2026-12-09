/*
 * Perverzija DB：资料全的影片源（不可播放）。
 *
 * 接口：GET https://api.perverzija.com/v1/scenes?q=&page=&per_page=
 * 无需 key，120 次/分/IP，数据每 3 小时刷新。
 *
 * 实测边界（2026-12-08）：
 *  - 参数名是 `q`（与 AdultEmbed 的 `query` 相反，两个源不能混用）；
 *  - `per_page` 上限 100，传 101 返回 400 invalid_parameter；
 *  - 页码越界返回 **400**（不是空数组），必须归 failed/unavailable 而不是 empty；
 *  - 空 q 返回全库（total 420839），所以 q 为空必须在本地挡掉。
 *
 * 与 AdultEmbed 的关键差别：
 *  - 只给元数据，`urls.watch` 指向 tube.perverzija.com，**不保证能播放**；
 *    所以 HavenItem.playable = false，卡片与 content 都要如实标注。
 *  - 封面在 tube.perverzija.com，shell 实测直连超时，必须走带代理的缩略图链路。
 */
package io.github.mangi.eta.agent.web

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal object PerverzijaSource : HavenSource {
    override val id = "perverzija"
    override val displayName = "Perverzija"
    override val playable = false

    internal const val HOST = "api.perverzija.com"
    internal const val WATCH_HOST = "tube.perverzija.com"
    internal const val PAGE_HOST = "db.perverzija.com"

    private const val BASE = "https://api.perverzija.com/v1/"

    /** 服务端上限 100（传 101 返回 400），本地先挡一层。 */
    internal const val MAX_PER_PAGE = 100
    internal const val MAX_PAGE = 500

    /** 限流 120 次/分/IP；调用方（aggregator）负责不要在 auto 下滥调。 */
    internal const val RATE_LIMIT_PER_MINUTE = 120

    /**
     * 响应是否可信：未截断且终态主机仍是本源的 API 主机。
     *
     * 传输层会手动跟随重定向且不限制目标主机/协议（见 [isFromHost]），这里自己确认终态。
     */
    internal fun isTrustworthy(response: WebHttpResponse): Boolean =
        response.isTrustworthyFrom(HOST)

    // ── 可单测的纯函数 ────────────────────────────────────────────────────

    /**
     * 详情/播放页白名单。
     *
     * `urls.watch` 指向 tube.perverzija.com 的作品页，`urls.page` 指向 db.perverzija.com。
     * 都只接受这两个主机、且**排除后台路径**：
     * /wp-admin、/wp-login.php 这类路径不能让卡片把用户带进去。
     */
    internal fun safePageUrl(raw: String?): String {
        val url = HavenSearch.publicHttps(raw) ?: return ""
        val host = url.host.lowercase()
        if (host != WATCH_HOST && host != PAGE_HOST) return ""
        val path = url.encodedPath
        if (path.startsWith("/wp-admin") || path.startsWith("/wp-login") ||
            path.startsWith("/wp-json") || path.startsWith("/xmlrpc")
        ) {
            return ""
        }
        return url.toString()
    }

    internal fun buildUrl(query: String, page: Int, perPage: Int): HttpUrl? =
        BASE.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("scenes")
            ?.addQueryParameter("q", query)
            ?.addQueryParameter("page", page.coerceIn(1, MAX_PAGE).toString())
            ?.addQueryParameter("per_page", perPage.coerceIn(1, MAX_PER_PAGE).toString())
            ?.build()

    /** 解析一页；`data` 缺失或不是数组返回 null（当归 unavailable）。 */
    internal fun parse(body: String): HavenSourceResult? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val data = root.optJSONArray("data") ?: return null
        val items = ArrayList<HavenItem>(data.length())
        for (index in 0 until data.length()) {
            val item = data.optJSONObject(index) ?: continue
            val id = item.opt("id")?.toString()?.trim().orEmpty()
            if (id.isEmpty() || !id.all(Char::isDigit)) continue
            val urls = item.optJSONObject("urls")
            // 优先 watch（自家作品页），没有就退到 db 详情页；两者都过白名单。
            val target = safePageUrl(urls?.optString("watch").orEmpty())
                .ifEmpty { safePageUrl(urls?.optString("page").orEmpty()) }
            items += HavenItem(
                slug = id,
                title = item.optString("title").trim()
                    .ifEmpty { item.optString("scene_title").trim() },
                posterUrl = HavenSearch.safePerverzijaCover(item.optString("cover")),
                url = target,
                sourceId = "perverzija",
                sourceName = displayName,
                durationSeconds = item.optInt("duration", 0).coerceAtLeast(0),
                performers = performersOf(item),
                studio = item.optJSONObject("studio")?.optString("name").orEmpty().trim(),
                playable = false,
            )
        }
        val meta = root.optJSONObject("meta")
        val page = meta?.optInt("page", 1) ?: 1
        val pages = meta?.optInt("pages", 0) ?: 0
        return HavenSourceResult(
            items = items,
            status = if (items.isEmpty()) HavenStatus.EMPTY else HavenStatus.OK,
            hasNextPage = pages > 0 && page < pages,
        )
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
            // 404/400 都是端点或参数层面的问题（越界页实测返回 400），
            // 不是「这个词没结果」——不能归 empty，否则模型会说「没有这条片子」。
            return HavenSourceResult(
                status = when (response.status) {
                    400, 404 -> HavenStatus.UNAVAILABLE
                    else -> HavenStatus.FAILED
                },
            )
        }
        // 截断或终态主机跑偏（上游重定向）都归 unavailable：结构不可信，不能当 JSON 解析。
        if (!isTrustworthy(response)) return HavenSourceResult(status = HavenStatus.UNAVAILABLE)
        return parse(String(response.bytes, Charsets.UTF_8))
            ?: HavenSourceResult(status = HavenStatus.UNAVAILABLE)
    }

    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
}
