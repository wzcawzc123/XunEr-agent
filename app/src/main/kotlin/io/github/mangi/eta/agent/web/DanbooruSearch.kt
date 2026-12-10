/*
 * 基于 Mangi-11/Eta（GPL-3.0）扩展
 * 作者：是你吗薰儿
 */
package io.github.mangi.eta.agent.web

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject

/**
 * Danbooru 图源：公开 API、**无需登录即可取到 R-18**（带 rating 分级）。
 *
 * 为什么加它：Pixiv 对匿名访客过滤 R-18，而 Eta 的搜图是匿名请求，所以搜不到露骨内容。
 * Danbooru 匿名就能取，且 rating 字段直接标明 g/s/e，可以精确控制分级。
 *
 * 与 Safebooru 的关系：同属 Danbooru 系标签体系（英文 romanized 下划线），
 * 所以标签推导逻辑可以复用；区别是 Danbooru 有 R-18、有作者字段、图在 cdn.donmai.us。
 *
 * 实测确认（2026-12-06）：
 *  - 匿名 200，无 Cloudflare
 *  - `page` 是页码，page=1/2 返回不同结果
 *  - `rating:explicit` 过滤有效，返回全是 e
 *  - cdn.donmai.us **无防盗链**，带不带 Referer 都 200
 */
internal object DanbooruSearch {
    const val TOOL_SOURCE = "danbooru"

    private val api: HttpUrl = "https://danbooru.donmai.us/posts.json".toHttpUrl()

    /**
     * 结果总数接口。手动分页要靠它把「页码越界」和「这个词真的没图」分开——
     * 两者在 posts.json 上都表现为 `[]`，只看单页响应无法区分（实测：16 页的词，page=17 与
     * 一个完全没结果的标签返回的结构完全相同）。
     */
    private val counts: HttpUrl = "https://danbooru.donmai.us/counts/posts.json".toHttpUrl()

    /** 单次最多取多少；与 Pixiv 的 MAX_WORKS 对齐。 */
    const val MAX_POSTS = 24

    /**
     * 响应是否可信：未截断且终态主机仍是 Danbooru。
     *
     * 传输层会手动跟随重定向且不限制目标主机/协议，所以这里必须自己确认终态——
     * 上游一个 302 就能把请求带进内网或降级成明文 http。
     */
    internal fun isTrustworthy(response: WebHttpResponse): Boolean =
        response.isTrustworthyFrom(api.host)

    /** 计数接口的同一道校验（与 [isTrustworthy] 同域，但按各自 base URL 取主机）。 */
    internal fun isCountTrustworthy(response: WebHttpResponse): Boolean =
        response.isTrustworthyFrom(counts.host)

    /**
     * 分级。**默认 [General]**——R-18 必须显式要求，不能被默认搜出来。
     *
     * 注意 Danbooru 只有三档：g(eneral) / s(ensitive) / e(xplicit)，
     * 没有 safe 这一档（它的 "s" 是 sensitive，不是 safe）。
     */
    enum class Rating(val wire: String?, val label: String) {
        General("g", "全年龄"),
        Sensitive("s", "敏感"),
        Explicit("e", "R-18"),
        All(null, "不限"),
        ;

        companion object {
            fun parse(raw: String?): Rating = when (raw?.trim()?.lowercase()) {
                "general", "g", "safe" -> General
                "sensitive", "s" -> Sensitive
                "explicit", "e", "r18", "r-18", "nsfw" -> Explicit
                "all", "any" -> All
                else -> General
            }
        }
    }

    /**
     * 搜索一页。`page` 是页码（从 1 开始，Danbooru 的惯例），不是条目偏移。
     *
     * @param rating 分级过滤；[Rating.All] 时不加过滤
     */
    fun search(
        transport: WebHttpTransport,
        tag: String,
        limit: Int,
        page: Int = 1,
        rating: Rating = Rating.General,
        includeVariants: Boolean = false,
    ): List<ImageSearchWork> {
        if (tag.isBlank()) return emptyList()
        val url = apiUrl(tag, limit, page, rating, includeVariants)
        val response = transport.request(
            url.toString(),
            "GET",
            headers = mapOf("User-Agent" to ImageSearch.USER_AGENT),
            maxBytes = 1024 * 1024,
        )
        if (response.status != 200 || !isTrustworthy(response)) {
            throw WebRequestException("IMAGE_SOURCE_UNAVAILABLE", "Danbooru 暂不可用", response.status)
        }
        val body = response.bytes.toString(Charsets.UTF_8).trim()
        if (body.isEmpty() || body == "[]") return emptyList()
        return parse(JSONArray(body), limit, tag)
    }

    internal fun apiUrl(
        tag: String,
        limit: Int,
        page: Int,
        rating: Rating,
        includeVariants: Boolean,
    ): HttpUrl {
        return api.newBuilder()
            .addQueryParameter("limit", limit.coerceIn(1, MAX_POSTS).toString())
            .addQueryParameter("page", page.coerceAtLeast(1).toString())
            .addQueryParameter("tags", tagsOf(tag, rating, includeVariants))
            .build()
    }

    /**
     * 查询用的标签串：标签 + 分级 + 变体过滤。
     *
     * 抽出来是为了让 `posts.json` 与 `counts/posts.json` 用**完全相同**的过滤条件——
     * 两边口径一旦不一致，算出来的总页数就和真实能翻到的页数对不上，
     * 「页码越界」会误判。
     *
     * 变体去重背景：Danbooru 上同一张原图的改版／裁剪／差分会被建成 child post（parent_id 非空），
     * 直接搜同一个标签时它们会挤掉真正的独立作品。`parent:none` 只保留无父帖的根帖。
     * 实测代价（2026-12-07）：wuthering_waves 63023 → 45091（-28.5%），
     * rating:explicit 4676 → 2223（-52.5%，R-18 变体占比更高）。
     * 已知局限：同一次上传的连拍（连续 id、彼此无 parent 关联）滤不掉。
     */
    internal fun tagsOf(tag: String, rating: Rating, includeVariants: Boolean): String = buildString {
        append(tag)
        rating.wire?.let { append(" rating:").append(it) }
        // 调用方若已显式给出 parent: 条件，就不再追加，避免冲突。
        if (!includeVariants && !tag.contains("parent:")) append(" parent:none")
    }

    /**
     * 结果总数（分页用）。
     *
     * 失败一律抛异常，由调用方降级——**不要**在这里吞掉错误返回 0：
     * 0 会被上层解释成「这个词没有内容」，从而把网络故障报成空结果，
     * 正是 5.16.0 修过的那类误判。
     */
    fun count(transport: WebHttpTransport, tag: String, rating: Rating, includeVariants: Boolean): Int {
        if (tag.isBlank()) return 0
        val url = counts.newBuilder()
            .addQueryParameter("tags", tagsOf(tag, rating, includeVariants))
            .build()
        val response = transport.request(
            url.toString(),
            "GET",
            headers = mapOf("User-Agent" to ImageSearch.USER_AGENT),
            maxBytes = 64 * 1024,
        )
        if (response.status != 200 || !isCountTrustworthy(response)) {
            throw WebRequestException("IMAGE_SOURCE_UNAVAILABLE", "Danbooru 计数接口暂不可用", response.status)
        }
        val body = response.bytes.toString(Charsets.UTF_8).trim()
        if (body.isEmpty()) return 0
        return JSONObject(body).optJSONObject("counts")?.optInt("posts", 0) ?: 0
    }

    /**
     * 只接受 donmai.us 自己的图片主机。
     *
     * 实测（2026-12-09）：`large_file_url` 与 `file_url` 都在 `cdn.donmai.us`。
     * 此前这两个字段是原样塞进作品的，响应数据可以把缩略图/原图指向**任意公网 https 主机**
     * （加载器只挡内网，不挡公网）——等于跟踪像素 + 泄露设备 IP 与 UA。
     */
    private fun danbooruImageUrl(raw: String?): String? {
        val url = ImageSearch.publicHttps(raw ?: return null) ?: return null
        val host = url.host.lowercase().trimEnd('.')
        return if (host == "cdn.donmai.us" || host.endsWith(".donmai.us")) url.toString() else null
    }

    /**
     * 单测入口：把 private 的 [parse] 暴露成 internal，让 ImageSearchPopularityTest 能在不联网的
     * 前提下断言字段映射（尤其是新增的 score / fav_count）。
     *
     * 不加 `@VisibleForTesting` 依赖（项目未引入 annotations 库），靠 internal + 命名说明意图。
     */
    internal fun parseForTest(array: JSONArray, limit: Int, searchTag: String): List<ImageSearchWork> =
        parse(array, limit, searchTag)

    private fun parse(array: JSONArray, limit: Int, searchTag: String): List<ImageSearchWork> = buildList {
        for (index in 0 until array.length()) {
            if (size >= limit) break
            val post = array.optJSONObject(index) ?: continue
            val postId = post.optLong("id")
            if (postId <= 0L) continue
            // 缩略图优先用 sample（约 850px），180x180 的 preview 在卡片里会糊；
            // 两者都取不到（或主机不在白名单）就跳过这条——没有可加载的图 URL，卡片渲染不出来。
            val imageUrl = danbooruImageUrl(post.optString("large_file_url"))
                ?: danbooruImageUrl(post.optString("preview_file_url"))
                ?: continue
            val original = danbooruImageUrl(post.optString("file_url"))
            val characters = post.optString("tag_string_character").orEmpty()
            add(
                ImageSearchWork(
                    id = "danbooru:$postId",
                    title = titleFromCharacters(characters, searchTag, postId).take(160),
                    // Danbooru 有明确的作者标签，不像 Safebooru 只能留空。
                    // 多画师标签会整串拼进来，必须截断（与 Commons / Pixiv 同一口径）。
                    artist = post.optString("tag_string_artist").orEmpty().replace('_', ' ').take(80),
                    thumbnail = imageUrl,
                    pages = 1,
                    width = post.optInt("image_width"),
                    height = post.optInt("image_height"),
                    sourceUrl = "https://danbooru.donmai.us/posts/$postId",
                    license = null,
                    originalUrl = original,
                    // 实测确认（2026-12-07，真机响应）：score / fav_count 都是顶层整数字段。
                    // 默认排序下新图只有个位数分（实测 score=9），order:score 下头部有 1643 分——
                    // 差 183 倍，所以这两个值对「挑好图」的信息量远大于返回顺序本身。
                    score = post.optInt("score"),
                    favCount = post.optInt("fav_count"),
                ),
            )
        }
    }

    /**
     * 标题：优先用与搜索词相关的角色标签，其次第一个角色标签，最后用编号。
     *
     * 与 Safebooru 同一套思路——避免标题变成与搜索无关的角色名。
     */
    internal fun titleFromCharacters(characters: String, searchTag: String, postId: Long): String {
        val parts = characters.split(' ').filter { it.isNotBlank() }
        val anchorWord = searchTag.lowercase().substringBefore('(').trim('_')
        val anchor = if (anchorWord.isEmpty()) {
            null
        } else {
            parts.firstOrNull { it.lowercase().contains(anchorWord) }
        }
        return (anchor ?: parts.firstOrNull())?.replace('_', ' ') ?: "Danbooru #$postId"
    }
}
