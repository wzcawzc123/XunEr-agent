/*
 * 基于 Mangi-11/Eta（GPL-3.0）扩展
 * 作者：是你吗薰儿
 */
package io.github.mangi.eta.agent.web

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray

/**
 * e621 图源：**可取 R-18**、规格与社区评分都很高的 booru。
 *
 * 为什么加它（2026-12-10 实测，同标签 `hatsune_miku` 各抽 100 条对比）：
 *  - 分辨率中位 2000×2048（Danbooru 1655×1884、xbooru 1268×1584）；
 *  - score 中位 20.5 / 最高 1368，fav_count 中位 29.5 / 最高 2695（Danbooru 4/145 与 3/134）；
 *  - `order:score` / `order:favcount` / `parent:none` 都支持（xbooru 不支持排序）。
 *
 * 代价与坑（都已实测）：
 *  - **内容偏 furry**（`anthro` 是它的高量标签），所以不进 auto，只在显式 `source=e621` 时查；
 *  - **默认查询就会返回 explicit**（`tags=landscape` 首条就是 `rating: e`）——
 *    所以默认强制 `rating:s`，且解析期再按分级过滤一道，与 Konachan 同一思路；
 *  - 缩略图**不在** `files.sample.url`，而是 `files.sample.jpg` / `.webp`（`url` 字段是空的）；
 *    抽 100 条有 8 条没有 sample，只能回退 `files.preview.jpg`；
 *  - `files.meta.ext` 会是 `mp4`（有视频帖），必须按扩展名过滤，否则会拿视频当图片；
 *  - `tags` 是**扁平 list**，没有 `artist:` / `character:` 前缀（实测 0%），
 *    所以标题只能启发式推导、作者留空；
 *  - **必须带可识别 User-Agent**，否则 403；App 自己的 `ImageSearch.USER_AGENT` 已实测可用；
 *  - 图片主机统一 `static1.e621.net`；`limit` 上限 320，`page` 从 1 起（原生页码）。
 */
internal object E621Search {
    const val TOOL_SOURCE = "e621"

    private val api: HttpUrl = "https://e621.net/posts.json".toHttpUrl()

    /** 单次最多取多少；与其它图源对齐。 */
    const val MAX_POSTS = 24

    /** 手动分页固定每页条数：页码是服务端原生的，但条数必须固定，否则「第 N 页」不可复现。 */
    const val PAGE_SIZE = 24

    /** 响应上限：e621 单条带完整 tags/description/sources，比 Danbooru 胖，1MB 不够。 */
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

    /** 只收这些扩展名；mp4/webm/swf 等一律跳过（站内确有视频帖）。 */
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp")

    /**
     * 分级。**默认 [Safe]**——e621 默认查询就会返回 explicit，必须强制全年龄。
     *
     * 注意与 Danbooru 的差异：Danbooru 的 `s` 是 sensitive，e621 的 `s` 是 safe，
     * 所以这里独立映射，不能复用 [DanbooruSearch.Rating]。
     */
    enum class Rating(val wire: String?) {
        Safe("s"),
        Questionable("q"),
        Explicit("e"),
        All(null),
        ;

        companion object {
            fun parse(raw: String?): Rating = when (raw?.trim()?.lowercase()) {
                "general", "safe", "s", "g" -> Safe
                "sensitive", "questionable", "q" -> Questionable
                "explicit", "e", "r18", "r-18", "nsfw" -> Explicit
                "all", "any" -> All
                else -> Safe
            }
        }
    }

    /** 帖子页地址。 */
    internal fun postUrl(id: Long): String = "https://e621.net/posts/$id"

    /**
     * 标签表达式：原样标签 + 分级 + 可选 `parent:none`。
     *
     * 调用方自带 `rating:` / `parent:` 时不重复追加，避免自相矛盾。
     */
    internal fun tagsOf(tag: String, rating: Rating, includeVariants: Boolean): String = buildString {
        append(tag)
        if (rating.wire != null && !tag.contains("rating:")) append(" rating:").append(rating.wire)
        if (!includeVariants && !tag.contains("parent:")) append(" parent:none")
    }

    /** 拼一页的请求地址。`page` 从 1 起，是服务端原生页码。 */
    internal fun buildUrl(
        tag: String,
        limit: Int,
        page: Int,
        rating: Rating,
        includeVariants: Boolean,
    ): HttpUrl = api.newBuilder()
        .addQueryParameter("tags", tagsOf(tag, rating, includeVariants))
        .addQueryParameter("limit", limit.coerceIn(1, MAX_POSTS).toString())
        .addQueryParameter("page", page.coerceAtLeast(1).toString())
        .build()

    /** 响应是否可信：未截断且终态主机仍是 e621.net。 */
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
        rating: Rating = Rating.Safe,
        includeVariants: Boolean = false,
    ): List<ImageSearchWork> {
        if (tag.isBlank()) return emptyList()
        val url = buildUrl(tag, limit, page, rating, includeVariants)
        val response = transport.request(
            url.toString(),
            "GET",
            headers = mapOf("User-Agent" to ImageSearch.USER_AGENT),
            maxBytes = MAX_RESPONSE_BYTES,
        )
        if (response.status != 200 || !isTrustworthy(response)) {
            throw WebRequestException("IMAGE_SOURCE_UNAVAILABLE", "e621 暂不可用", response.status)
        }
        val body = response.bytes.toString(Charsets.UTF_8).trim()
        if (body.isEmpty() || body == "[]") return emptyList()
        return parse(JSONArray(body), limit, tag, rating)
    }

    /** 单测入口：把 private 的 [parse] 暴露成 internal。 */
    internal fun parseForTest(
        array: JSONArray,
        limit: Int,
        searchTag: String,
        rating: Rating = Rating.Safe,
    ): List<ImageSearchWork> = parse(array, limit, searchTag, rating)

    private fun parse(
        array: JSONArray,
        limit: Int,
        searchTag: String,
        rating: Rating,
    ): List<ImageSearchWork> = buildList {
        for (index in 0 until array.length()) {
            if (size >= limit) break
            val post = array.optJSONObject(index) ?: continue
            val postId = post.optLong("id")
            if (postId <= 0L) continue
            val files = post.optJSONObject("files") ?: continue
            // 视频帖（mp4/webm/swf）一律跳过：图片管线解不了，也不该当图片展示。
            val ext = files.optJSONObject("meta")?.optString("ext")?.lowercase().orEmpty()
            if (ext !in IMAGE_EXTENSIONS) continue
            // 解析期再按分级过滤一道：即使服务端行为变化，也不会漏出非目标分级的内容。
            if (rating.wire != null && post.optString("rating") != rating.wire) continue
            // 缩略图优先 sample（约 850px），回退 preview（256px），再回退原图。
            val thumbnail = e621Https(files.optJSONObject("sample")?.optString("jpg"))
                ?: e621Https(files.optJSONObject("preview")?.optString("jpg"))
                ?: e621Https(files.optJSONObject("original")?.optString("url"))
                ?: continue
            val original = e621Https(files.optJSONObject("original")?.optString("url"))
            val tags = post.optJSONArray("tags")?.let { array2 ->
                (0 until array2.length()).mapNotNull { array2.optString(it).takeIf(String::isNotBlank) }
            }.orEmpty()
            val stats = post.optJSONObject("stats")
            add(
                ImageSearchWork(
                    id = "$TOOL_SOURCE:$postId",
                    title = titleFromTags(tags, postId, searchTag),
                    // tags 是扁平 list，没有 artist: 前缀（实测 0%），作者无法可靠识别，留空。
                    artist = "",
                    thumbnail = thumbnail,
                    pages = 1,
                    width = files.optJSONObject("original")?.optInt("width") ?: 0,
                    height = files.optJSONObject("original")?.optInt("height") ?: 0,
                    sourceUrl = postUrl(postId),
                    license = null,
                    originalUrl = original,
                    score = stats?.optJSONObject("score")?.optInt("total") ?: 0,
                    favCount = stats?.optInt("fav_count") ?: 0,
                ),
            )
        }
    }

    /** 只接受 e621.net 自己的图片主机，且必须 https/443/无凭据。 */
    private fun e621Https(raw: String?): String? {
        val url = ImageSearch.publicHttps(raw ?: return null) ?: return null
        val host = url.host.lowercase().trimEnd('.')
        return if (host == "static1.e621.net" || host.endsWith(".e621.net")) url.toString() else null
    }

    /**
     * 标题：e621 没有作品名字段，`tags` 是扁平 list（无角色/画师分类）。
     *
     * 与 Safebooru / Konachan 同一思路：锚定本次搜索词 → 第一个非噪音标签 → 兜底编号。
     */
    internal fun titleFromTags(tags: List<String>, id: Long, searchTag: String): String {
        val anchorWord = searchTag.lowercase().substringBefore('(').trim('_')
        val anchor = if (anchorWord.isEmpty()) {
            null
        } else {
            tags.firstOrNull { it.lowercase().contains(anchorWord) }
        }
        val fallback = tags.firstOrNull { tag ->
            tag.length >= 3 && tag.lowercase() !in NOISE_TAGS && !tag.all(Char::isDigit)
        }
        return (anchor ?: fallback)?.replace('_', ' ')?.take(160) ?: "e621 #$id"
    }

    private val NOISE_TAGS = setOf(
        "highres", "absurdres", "lowres", "translated", "commentary", "tagme",
        "jpeg_artifacts", "wallpaper", "scan", "official_art", "digital_media_(artwork)",
        "1girl", "1boy", "solo", "anthro", "fur", "english_text", "text",
    )
}
