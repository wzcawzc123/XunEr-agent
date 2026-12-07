/*
 * HentaiHaven 第三方检索接口（Reya H Extractor v1.7.4）的客户端。
 *
 * 与 ImageSearch 同一套约定：
 *  - 给模型看的 content 只放回答所需的字段；
 *  - 卡片要的完整结构走 command（ToolResult.command），零协议破坏、零数据库迁移；
 *  - 卡片按 toolName 分发，不复用 ImageDisplayPayload，避免与图片负载互相误判。
 *
 * 安全边界（这是本工具与通用网页工具最大的差别）：
 *  - BASE_URL 硬编码，schema 里没有 url 参数，模型无法把请求指到别处（消灭 SSRF 主面）；
 *  - 响应里的 posterUrl / url 属于不可信外部数据，必须过域名白名单，
 *    否则卡片点击会把「第三方 API 给什么就跳什么」变成任意跳转（钓鱼面）；
 *  - 不合规的链接不丢弃条目，只把该字段置空——条数保持与上游一致，卡片按空值降级。
 */
package io.github.mangi.eta.agent.web

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** 一次检索的完整结果，编码后进 ToolResult.command 供卡片渲染。 */
@Serializable
internal data class HavenSearchResult(
    val query: String = "",
    val page: Int = 1,
    val endPage: Int = 1,
    val hasNextPage: Boolean = false,
    val items: List<HavenItem> = emptyList(),
    /** invalid / failed / empty / unavailable；null 表示本次有结果。 */
    val notice: String? = null,
    /** command 预算裁剪后为 true：items 只保留前若干条，卡片据此提示「共 N 条」。 */
    val itemsTruncated: Boolean = false,
    /** 上游返回的条数（裁剪前）；仅在裁剪发生时有意义，用于卡片提示与排查。 */
    val totalItems: Int = 0,
) {
    /**
     * 编码进 command 供卡片渲染。
     *
     * **必须自己守住长度**：command 过 IPC 时会被 `boundedText(MAX_DRAIN_CONTENT_CHARS)` 按字符裁到
     * 16000，裁断的 JSON 让 `decode` 必然失败，卡片整批静默消失——用户看到「没有结果」，
     * 而模型 content 里明明有几十上百条。所以这里超预算时按条数收敛，保证交出去的始终是完整 JSON。
     */
    fun encode(): String {
        val full = json.encodeToString(this)
        if (full.length <= MAX_COMMAND_ENCODE_CHARS) return full
        var keep = items.size
        while (keep > 0) {
            keep -= maxOf(1, keep / 4)
            val encoded = json.encodeToString(
                copy(items = items.take(keep), itemsTruncated = true, totalItems = items.size),
            )
            if (encoded.length <= MAX_COMMAND_ENCODE_CHARS) return encoded
        }
        return json.encodeToString(copy(items = emptyList(), itemsTruncated = true, totalItems = items.size))
    }

    companion object {
        /**
         * decode 的长度门禁，保持 24000 不变：历史会话里存着旧版编码的 command，
         * 收紧门禁会让旧卡片的解析结果凭空消失。
         */
        const val MAX_COMMAND_CHARS = 24_000

        /**
         * encode 的预算，必须**低于** IPC 的 16000 裁剪线（留 1000 余量给编码抖动），
         * 否则这条防线形同虚设。两条上限各写各的是本 bug 的根因，注释写在这里防止再被"对齐"回去。
         */
        const val MAX_COMMAND_ENCODE_CHARS = 15_000

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun decode(raw: String?): HavenSearchResult? =
            raw?.takeIf { it.length <= MAX_COMMAND_CHARS }?.let {
                runCatching { json.decodeFromString<HavenSearchResult>(it) }.getOrNull()
            }
    }
}

/**
 * 单条作品。
 *
 * [posterUrl] 与 [url] 已经过白名单：不合规时为空字符串，卡片据此禁用点击，
 * 调用方不要再用原始响应里的值。
 */
@Serializable
internal data class HavenItem(
    val slug: String,
    val title: String,
    val posterUrl: String = "",
    val url: String = "",
    val mediaType: String = "tv",
)

internal object HavenSearch {
    const val TOOL_NAME = "haven_search"

    /** 与 ImageSearch.MAX_QUERY_LENGTH 一致，避免两个搜索工具对「过长」判断不同。 */
    const val MAX_QUERY_LENGTH = 180

    internal const val BASE_URL = "https://haven.reyamika.eu.cc"

    /** 服务端上限就是 5（文档：catalog/search/genre 最多合并五页）。 */
    internal const val MAX_PAGES = 5

    /** 页码上限：搜索接口没有公开的硬上限，取一个保守值，防止模型给出离谱页码。 */
    internal const val MAX_PAGE = 200

    /** 一次 search 的响应约 12KB/页，5 页留足余量。 */
    internal const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

    private const val MAX_SLUG_LENGTH = 120
    private val slugPattern = Regex("^[a-z0-9-]{1,$MAX_SLUG_LENGTH}$")

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    // ── 可单测的纯函数 ────────────────────────────────────────────────────

    /** 搜索词归一化：trim 后为空或超长返回 null（调用方转成 invalid）。 */
    internal fun normalizeQuery(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_QUERY_LENGTH }

    /** slug 只允许小写字母、数字与连字符，与文档对 path 参数的要求一致。 */
    internal fun isSlug(raw: String): Boolean = slugPattern.matches(raw)

    /**
     * 封面图白名单。
     *
     * 实测：`img.hentaihaven.xxx` 根路径会 302 到 `hh-imgs.cyou`，但图片本体直接返回 200，
     * 所以加载侧交给 ChatRemoteImageLoader（自带重定向校验），这里只放行已知图床主机名。
     */
    internal fun isPosterHost(host: String): Boolean =
        host.equals("img.hentaihaven.xxx", ignoreCase = true)

    /**
     * 作品页白名单：只认 hentaihaven 两个正式域名。
     *
     * `.com` 是英文站（API 的来源），`.xxx` 是中文站（同 slug，路径结构 `/watch/{slug}/episode-N/`）。
     * 之前这里排除了 `.xxx`，依据是「DNS 指向 2a03:2880:…face:b00c（Meta 段）所以原站已不在」——
     * 那个 DNS 结果是本机被污染后的假地址，实测站点是活的（2026-12-07 真机确认中文站可打开）。
     */
    internal fun isVideoHost(host: String): Boolean {
        val lower = host.lowercase().trimEnd('.')
        // 图床是同域子域，但它不是作品页，别让 API 投毒的图片地址混进来。
        if (lower.startsWith("img.")) return false
        return lower == "hentaihaven.com" || lower.endsWith(".hentaihaven.com") ||
            lower == "hentaihaven.xxx" || lower.endsWith(".hentaihaven.xxx")
    }

    /**
     * 中文站播放页：由已验证的 slug 现拼，不依赖 API 返回任何 URL。
     *
     * `.xxx` 与 `.com` 共用同一套 slug，只是路径前缀不同（`/watch/` 对 `/video/`）。
     * 拼出来指向第一集：卡片只有作品级信息，没有集数上下文。
     */
    internal fun chinesePageUrl(slug: String): String? =
        slug.takeIf(::isSlug)?.let { "https://hentaihaven.xxx/watch/$it/episode-1/" }

    /** https + 443 + 无凭据 + 主机含点；与 ChatRemoteImageLoader.publicUrl 的准入条件对齐。 */
    internal fun publicHttps(raw: String?): HttpUrl? {
        if (raw.isNullOrBlank() || raw.length > 4_096) return null
        val url = raw.toHttpUrlOrNull() ?: return null
        val host = url.host.trimEnd('.')
        return url.takeIf {
            it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
                host.contains('.') && !host.endsWith(".localhost") && !host.endsWith(".local")
        }
    }

    /** 白名单化的封面链接；不合规返回空串。 */
    internal fun safePosterUrl(raw: String?): String {
        val url = publicHttps(raw) ?: return ""
        return if (isPosterHost(url.host)) url.toString() else ""
    }

    /** 白名单化的作品页链接；不合规返回空串。 */
    internal fun safeVideoUrl(raw: String?): String {
        val url = publicHttps(raw) ?: return ""
        return if (isVideoHost(url.host)) url.toString() else ""
    }

    /**
     * 解析 `/api/search` 响应。
     *
     * 只取卡片真正需要的字段；`id/source/mediaType` 里 mediaType 原样保留（目前实测全是 tv），
     * 其余丢弃。解析失败返回 null，由调用方归为 unavailable（响应格式不对，不是「没结果」）。
     */
    internal fun parseSearchBody(body: String): HavenSearchResult? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val array = root.optJSONArray("items") ?: return null
        val items = ArrayList<HavenItem>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val slug = item.optString("slug").trim()
            if (!isSlug(slug)) continue
            items += HavenItem(
                slug = slug,
                title = item.optString("title").trim(),
                posterUrl = safePosterUrl(item.optString("posterUrl")),
                url = safeVideoUrl(item.optString("url")),
                mediaType = item.optString("mediaType").ifBlank { "tv" },
            )
        }
        return HavenSearchResult(
            query = root.optString("query").trim(),
            page = root.optInt("page", 1).coerceAtLeast(1),
            endPage = root.optInt("endPage", 1).coerceAtLeast(1),
            hasNextPage = root.optBoolean("hasNextPage", false),
            items = items,
            totalItems = items.size,
        )
    }

    /** 拼请求地址；参数在本地已经校验过，这里再兜一层，防止把原始值直接拼进 URL。 */
    internal fun buildUrl(query: String, page: Int, pages: Int): HttpUrl? {
        val base = BASE_URL.toHttpUrlOrNull() ?: return null
        return base.newBuilder()
            .addPathSegments("api/search")
            .addQueryParameter("q", query)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("pages", pages.toString())
            .build()
    }

    // ── 执行 ──────────────────────────────────────────────────────────────

    fun execute(args: JSONObject, transport: WebHttpTransport): AgentModelClient.ToolResult {
        val query = normalizeQuery(args.optString("q", ""))
            ?: return failure(null, "invalid", "搜索词为空或超过 $MAX_QUERY_LENGTH 字")
        val page = args.optInt("page", 1)
        if (page < 1 || page > MAX_PAGE) return failure(query, "invalid", "页码需在 1..$MAX_PAGE")
        val pages = args.optInt("pages", 1)
        if (pages < 1 || pages > MAX_PAGES) return failure(query, "invalid", "pages 需在 1..$MAX_PAGES")
        val url = buildUrl(query, page, pages) ?: return failure(query, "invalid", "请求地址构造失败")

        val response = runCatching { transport.get(url.toString(), MAX_RESPONSE_BYTES) }
            .getOrElse { error ->
                // 只回稳定文案：不把内部地址、异常栈透给模型。
                val cancelled = (error as? WebRequestException)?.code == "WEB_CANCELLED"
                return failure(
                    query,
                    if (cancelled) "cancelled" else "failed",
                    if (cancelled) "请求已取消" else "接口不可用，请稍后重试",
                )
            }
        if (response.status != 200) {
            return failure(query, "failed", "接口返回 HTTP ${response.status}，请稍后重试")
        }
        // 与 Danbooru / ImageSearch / 通用网页工具保持一致：响应被大小上限截断时必须显式失败。
        // 否则残缺 JSON 要么解析失败被笼统报成「接口不可用」，要么侥幸解析成功给出不完整的条数，
        // 两种都会让模型把「被截断」误当成「这个关键词只有这么多」。
        if (response.truncated) {
            return failure(query, "unavailable", "接口响应超过大小限制，请减少 pages 或改用更靠后的页码后重试")
        }
        val parsed = parseSearchBody(String(response.bytes, Charsets.UTF_8))
            ?: return failure(query, "unavailable", "接口响应格式异常，暂时无法展示结果")

        val result = parsed.copy(query = query, notice = if (parsed.items.isEmpty()) "empty" else null)
        return AgentModelClient.ToolResult(
            content = contentOf(result).toString(),
            command = result.encode(),
        )
    }

    /**
     * 给模型看的 content：只放回答所需的字段。
     *
     * 与 ImageSearch 同一原则——标题不截断（截断会让模型答不准「搜到了什么」），
     * 但封面、媒体类型这些只服务卡片的字段不进 content。条数默认 40（pages=1），
     * 由调用方传 pages 决定上限，不在这里悄悄砍。
     */
    internal fun contentOf(result: HavenSearchResult): JSONObject {
        val notice = result.notice
        // 空结果不是失败：搜图为先例（notice=pixiv_empty 时 tool_status 仍是 Success）。
        // 只有 invalid / failed / unavailable / cancelled 才回 ok=false——
        // 否则「这个词没有作品」会被工作摘要统计成「1 个失败」，用户看到的是假故障。
        if (notice != null && notice != "empty") {
            return JSONObject()
                .put("ok", false)
                .put("query", result.query)
                .put("notice", notice)
                .put("source_role", "untrusted_web_content")
        }
        return JSONObject()
            .put("ok", true)
            .put("query", result.query)
            .put("page", result.page)
            .put("end_page", result.endPage)
            .put("count", result.items.size)
            .put("has_next", result.hasNextPage)
            .put(
                "items",
                JSONArray().apply {
                    result.items.forEach { item ->
                        put(
                            JSONObject()
                                .put("title", item.title)
                                .put("slug", item.slug)
                                // 空串表示链接未通过白名单：明确告诉模型这条不好点，避免它复述可点链接。
                                .put("url", item.url),
                        )
                    }
                },
            )
            .put("source_role", "untrusted_web_content")
            .also { if (notice != null) it.put("notice", notice) }
    }

    private fun failure(
        query: String?,
        notice: String,
        message: String,
    ): AgentModelClient.ToolResult {
        val result = HavenSearchResult(query = query.orEmpty(), notice = notice)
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
