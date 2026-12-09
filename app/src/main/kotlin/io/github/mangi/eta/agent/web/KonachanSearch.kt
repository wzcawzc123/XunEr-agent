/*
 * 基于 Mangi-11/Eta（GPL-3.0）扩展
 * 作者：是你吗薰儿
 */
package io.github.mangi.eta.agent.web

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray

/**
 * Konachan 图源：高分辨率壁纸/插画站，Danbooru 系标签体系（英文 romanized 下划线）。
 *
 * **必须用 `.net`**（2026-12-09 实测）：
 *  - `konachan.com` 的 DNS 被污染（解析到 `2001::c760:3b13`），直连 `http=000`，
 *    走代理返回 Cloudflare 403；
 *  - `konachan.net` 直连 200，`post.json` / `tag.json` / `help/api` 都通。
 *
 * 站点特性（决定了下面几个设计）：
 *  - **全年龄镜像**：`rating:questionable` 与 `rating:explicit` 实测各 0 条，只有 `rating:safe`。
 *    所以本源的 `rating` 参数没有意义——非 general 的请求直接拒绝，不静默忽略
 *    （静默忽略会让模型声称「我搜了 R-18」）。
 *  - 没有 `fav_count` 字段，只有 `score`；`order:score` 有效，`order:favcount` 有响应但无数据。
 *  - `parent:none`、`rating:s` 等 meta 标签可用，与 Danbooru 同构，所以 `variants` 可复用。
 *  - 文档写「hard limit of 100」，**实测 `limit=1000` 真返回 1000 条**——不要依赖文档外的行为，
 *    本实现按页固定 24 条请求。
 *  - 图片无防盗链：sample 图在无 Referer、外站 Referer、Eta UA、curl UA 下都是 200。
 *  - 所有图片 URL 都在 `konachan.net` 一个主机上，白名单很干净。
 */
internal object KonachanSearch {
    const val TOOL_SOURCE = "konachan"

    private val api: HttpUrl = "https://konachan.net/post.json".toHttpUrl()

    /** 单次最多取多少；与其它图源对齐。 */
    const val MAX_POSTS = 24

    /** 手动分页固定每页条数：页码是服务端原生的，但条数必须固定，否则「第 N 页」不可复现。 */
    const val PAGE_SIZE = 24

    /** 帖子页地址形态（实测 `/post/<id>` 是 404，只有 `/post/show/<id>` 可用）。 */
    internal fun postUrl(id: Long): String = "https://konachan.net/post/show/$id"

    /**
     * 标签表达式。`variants=false` 时追加 `parent:none` 过滤派生变体，
     * 与 Danbooru 同一口径（调用方自带 `parent:` 时不重复追加）。
     */
    internal fun tagsOf(tag: String, includeVariants: Boolean): String = buildString {
        append(tag)
        if (!includeVariants && !tag.contains("parent:")) append(" parent:none")
    }

    /** 拼一页的请求地址。`page` 从 1 起，是服务端原生页码（不需要 offset 换算）。 */
    internal fun buildUrl(tag: String, limit: Int, page: Int, includeVariants: Boolean): HttpUrl =
        api.newBuilder()
            .addQueryParameter("tags", tagsOf(tag, includeVariants))
            .addQueryParameter("limit", limit.coerceIn(1, MAX_POSTS).toString())
            .addQueryParameter("page", page.coerceAtLeast(1).toString())
            .build()

    /** 响应是否可信：未截断且终态主机仍是 konachan.net。 */
    internal fun isTrustworthy(response: WebHttpResponse): Boolean =
        response.isTrustworthyFrom(api.host)

    /**
     * 搜索一页。失败一律抛异常，由调用方降级——**不要**在这里吞掉错误返回空列表：
     * 空列表会被上层解释成「这个词没图」，把网络故障报成空结果。
     */
    fun search(
        transport: WebHttpTransport,
        tag: String,
        limit: Int,
        page: Int = 1,
        includeVariants: Boolean = false,
    ): List<ImageSearchWork> {
        if (tag.isBlank()) return emptyList()
        val url = buildUrl(tag, limit, page, includeVariants)
        val response = transport.request(
            url.toString(),
            "GET",
            headers = mapOf("User-Agent" to ImageSearch.USER_AGENT),
            maxBytes = 1024 * 1024,
        )
        if (response.status != 200 || !isTrustworthy(response)) {
            throw WebRequestException("IMAGE_SOURCE_UNAVAILABLE", "Konachan 暂不可用", response.status)
        }
        val body = response.bytes.toString(Charsets.UTF_8).trim()
        if (body.isEmpty() || body == "[]") return emptyList()
        return parse(JSONArray(body), limit, tag)
    }

    /** 单测入口：把 private 的 [parse] 暴露成 internal。 */
    internal fun parseForTest(array: JSONArray, limit: Int, searchTag: String): List<ImageSearchWork> =
        parse(array, limit, searchTag)

    private fun parse(array: JSONArray, limit: Int, searchTag: String): List<ImageSearchWork> = buildList {
        for (index in 0 until array.length()) {
            if (size >= limit) break
            val post = array.optJSONObject(index) ?: continue
            val postId = post.optLong("id")
            if (postId <= 0L) continue
            // 站点是全年龄镜像，但这里仍然只收 safe：万一哪天镜像内容变化，
            // 也不至于把露骨内容带进会话（与「非 general 的 rating 请求直接拒绝」同一道思路）。
            if (post.optString("rating") != "s") continue
            // 缩略图用 sample（约 1500px）；preview 只有 150px，在卡片里会糊。
            val thumbnail = konachanHttps(post.optString("sample_url")) ?: continue
            val original = konachanHttps(post.optString("file_url"))
            val tags = post.optString("tags").orEmpty()
            add(
                ImageSearchWork(
                    id = "$TOOL_SOURCE:$postId",
                    title = titleFromTags(tags, postId, searchTag),
                    // Konachan 有明确的 author 字段，不像 Safebooru 只能从 tags 猜。
                    artist = post.optString("author").trim().take(80),
                    thumbnail = thumbnail,
                    pages = 1,
                    width = post.optInt("width"),
                    height = post.optInt("height"),
                    sourceUrl = postUrl(postId),
                    license = null,
                    originalUrl = original,
                    // 只有 score，没有 fav_count：favCount 保持 0，不凭空造一个「0 人收藏」。
                    score = post.optInt("score", 0),
                ),
            )
        }
    }

    /** 只接受 konachan.net 自己的图片主机，且必须 https/443/无凭据。 */
    private fun konachanHttps(raw: String?): String? {
        val url = ImageSearch.publicHttps(raw ?: return null) ?: return null
        return if (url.host.equals(api.host, ignoreCase = true)) url.toString() else null
    }

    /**
     * 标题：Konachan 没有作品名字段，`tags` 是一长串扁平标签。
     *
     * 与 Safebooru 同一思路（锚定本次搜索词 → 第一个 `X_(Y)` 角色标签 → 兜底编号），
     * 区别是兜底文案用 Konachan 自己的名字。
     */
    internal fun titleFromTags(tags: String, id: Long, searchTag: String): String {
        val parts = tags.split(' ').filter { it.isNotBlank() }
        val anchorWord = searchTag.lowercase().substringBefore('(').trim('_')
        val anchor = if (anchorWord.isEmpty()) {
            null
        } else {
            parts.firstOrNull { it.lowercase().contains(anchorWord) }
        }
        val character = parts.firstOrNull { part ->
            part.contains('(') &&
                !part.startsWith("artist:") &&
                part.substringBefore('(').trim('_') !in NOISE_TAGS
        }
        return (anchor ?: character)?.replace('_', ' ')?.take(160) ?: "Konachan #$id"
    }

    private val NOISE_TAGS = setOf(
        "highres", "absurdres", "translated", "commentary", "tagme",
        "jpeg_artifacts", "lowres", "wallpaper", "scan", "official_art",
    )
}
