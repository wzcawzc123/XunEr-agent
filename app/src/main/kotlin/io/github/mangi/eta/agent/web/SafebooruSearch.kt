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
 * Safebooru 图源：Danbooru 系全年龄分站的公开 API。
 *
 * 为什么加它：Pixiv 之外的同人图量很大，很多老作品/冷门角色在 Pixiv 按日文标签搜不到，
 * 而 safe 站的英文 romanized 标签覆盖得更好（实测 raiden_shogun 5895 条、ye_shunguang 517 条）。
 * 它是**全年龄站**，内容安全。
 *
 * 标签是它唯一的门槛：只认英文 romanized + 下划线，不认日文。所以按三级兜底：
 *   1. 调用方（或模型）给的英文标签，如 `raiden_shogun`
 *   2. 结果为空时，补一次「裸词」（去掉括号后缀），如 `kafka` 而不是 `kafka_(honkai:_star_rail)`
 *   3. 仍为空则如实报空，不猜
 */
internal object SafebooruSearch {
    const val TOOL_SOURCE = "booru"

    private val api: HttpUrl = "https://safebooru.org/index.php".toHttpUrl()

    /** 单次最多取多少个帖子；与 Pixiv 的 MAX_WORKS 对齐。 */
    const val MAX_POSTS = 24

    /** 每页固定条数：pid 的步长必须与它一致，否则 limit 一变页码就与条目位置错位。 */
    private const val PAGE_SIZE = 24

    /**
     * 响应是否可信：未截断且终态主机仍是 Safebooru。
     *
     * 传输层会手动跟随重定向且不限制目标主机/协议，所以这里必须自己确认终态。
     */
    internal fun isTrustworthy(response: WebHttpResponse): Boolean =
        response.isTrustworthyFrom(api.host)

    /**
     * 只接受 safebooru.org 自己的图片主机。
     *
     * 实测（2026-12-09）：`file_url` 与 `preview_url` 都在 `safebooru.org`。
     * 此前这两个字段原样塞进作品，响应数据可以把它们指向**任意公网 https 主机**
     * （加载器只挡内网，不挡公网）——等于跟踪像素 + 泄露设备 IP 与 UA。
     */
    private fun safebooruImageUrl(raw: String?): String? {
        val url = ImageSearch.publicHttps(raw ?: return null) ?: return null
        val host = url.host.lowercase().trimEnd('.')
        return if (host == "safebooru.org" || host.endsWith(".safebooru.org")) url.toString() else null
    }

    /** 直接把用户输入转成候选英文标签：保留字母数字下划线与括号，其余分隔符转下划线。 */
    internal fun candidateTags(raw: String): List<String> {
        val normalized = raw.trim().lowercase()
        if (normalized.isEmpty()) return emptyList()
        val cleaned = StringBuilder()
        for (ch in normalized) {
            when {
                ch.isLetterOrDigit() || ch == '_' || ch == '(' || ch == ')' || ch == ':' -> cleaned.append(ch)
                else -> if (cleaned.isNotEmpty() && cleaned.last() != '_') cleaned.append('_')
            }
        }
        val full = cleaned.toString().trim('_')
        if (full.isEmpty()) return emptyList()
        // 兜底候选：去掉括号里的作品名（`kafka_(honkai:_star_rail)` → `kafka`）
        val bare = full.substringBefore('(').trim('_')
        return listOf(full, bare).filter { it.isNotEmpty() }.distinct()
    }

    /**
     * 搜索。返回的作品 `sourceUrl` 指向帖子页、`originalUrl` 是原图直链
     * （实测可直连下载，无防盗链）。
     *
     * @param page 从 0 开始，对应 API 的 `pid`
     */
    /**
     * 搜索一页。**pid 是页码不是条目偏移**（实测 pid=0/21/24 分别返回首页/末页 13 条/空），
     * 所以请求永远按固定 [PAGE_SIZE] 条走，再按需要截断——否则 limit 一旦变小，
     * 页码与条目位置就错位，翻页会重复返回同一批。
     */
    fun search(
        transport: WebHttpTransport,
        tag: String,
        limit: Int,
        page: Int = 0,
    ): List<ImageSearchWork> {
        if (tag.isBlank()) return emptyList()
        val url = api.newBuilder()
            .addQueryParameter("page", "dapi")
            .addQueryParameter("s", "post")
            .addQueryParameter("q", "index")
            .addQueryParameter("limit", PAGE_SIZE.toString())
            .addQueryParameter("pid", page.coerceAtLeast(0).toString())
            .addQueryParameter("json", "1")
            .addQueryParameter("tags", tag)
            .build()
        val response = transport.request(
            url.toString(),
            "GET",
            headers = mapOf("User-Agent" to ImageSearch.USER_AGENT),
            maxBytes = 512 * 1024,
        )
        if (response.status != 200 || !isTrustworthy(response)) {
            throw WebRequestException("IMAGE_SOURCE_UNAVAILABLE", "Safebooru 暂不可用", response.status)
        }
        val body = response.bytes.toString(Charsets.UTF_8).trim()
        // 无结果时服务端返回空串（不是 `[]`），按空列表处理而不是报错。
        if (body.isEmpty() || body == "[]") return emptyList()
        return parse(JSONArray(body), limit, tag)
    }

    /** 单测入口：把 private 的 [parse] 暴露成 internal（与 DanbooruSearch 同一做法）。 */
    internal fun parseForTest(array: JSONArray, limit: Int, searchTag: String): List<ImageSearchWork> =
        parse(array, limit, searchTag)

    private fun parse(array: JSONArray, limit: Int, searchTag: String): List<ImageSearchWork> = buildList {
        for (index in 0 until array.length()) {
            if (size >= limit) break
            val post = array.optJSONObject(index) ?: continue
            val fileUrl = safebooruImageUrl(post.optString("file_url")) ?: continue
            val previewUrl = safebooruImageUrl(post.optString("preview_url")) ?: fileUrl
            val postId = post.optLong("id")
            if (postId <= 0L) continue
            val id = postId.toString()
            val tags = post.optString("tags").orEmpty()
            add(
                ImageSearchWork(
                    id = "safebooru:$id",
                    // 标题优先锚定本次搜索词；Safebooru 本身没有作品名字段。
                    // tags 是整条扁平标签串，必须截断（与 Commons / Pixiv 同一口径）。
                    title = titleFromTags(tags, id, searchTag).take(160),
                    artist = artistFromTags(tags).take(80),
                    thumbnail = previewUrl,
                    pages = 1,
                    width = post.optInt("width"),
                    height = post.optInt("height"),
                    sourceUrl = "https://safebooru.org/index.php?page=post&s=view&id=$id",
                    license = null,
                    originalUrl = fileUrl,
                ),
            )
        }
    }

    /**
     * 标题：**锚定本次搜索词**，因为它一定与用户想看的东西相关。
     *
     * Safebooru 没有作品名字段，tags 是一长串扁平标签（`highres`、`1girl`、画师名、
     * 别的角色名混在一起）。以前取「第一个带括号的标签」，结果标题经常变成
     * `highres` 或完全不相干的角色名，看起来像搜错了。
     *
     * 三级兜底：
     *   1. tags 里含本次搜索词的标签（锚点，最相关）
     *   2. 第一个「X_(Y)」形式且 X 不是噪音词的标签
     *   3. `Safebooru #id`
     */
    internal fun titleFromTags(tags: String, id: String, searchTag: String): String {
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
        return (anchor ?: character)?.replace('_', ' ') ?: "Safebooru #$id"
    }

    /**
     * 作者：Safebooru 没有独立作者字段，标签里偶有 `artist:` 前缀约定。
     * 取不到就返回空串——卡片侧已按 `isNotBlank` 判空并不显示这一栏，
     * 比填一个 24 条全一样的假值诚实。
     */
    internal fun artistFromTags(tags: String): String =
        tags.split(' ')
            .firstOrNull { it.startsWith("artist:") }
            ?.removePrefix("artist:")
            ?.replace('_', ' ')
            .orEmpty()

    /** 通用内容标签，作标题没有信息量。 */
    private val NOISE_TAGS = setOf(
        "highres", "lowres", "absurdres", "original", "commentary", "translated",
        "cover", "cover_page", "sample", "watermark", "text", "english_text",
        "japanese_text", "1girl", "1boy", "solo", "multiple_girls", "multiple_boys",
        "simple_background", "official_art", "alternate_costume",
    )

}
