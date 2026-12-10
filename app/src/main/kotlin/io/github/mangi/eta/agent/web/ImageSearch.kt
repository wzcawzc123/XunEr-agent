/*
 * 移植自 FvcJier/Eta_FJ（https://github.com/FvcJier/Eta_FJ）
 * 原作者：FvcJier（基于 Mangi-11/Eta，GPL-3.0）
 * 二改：是你吗薰儿
 */
package io.github.mangi.eta.agent.web

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup

@Serializable
internal data class ImageSearchResult(
    val query: String,
    val popular: Boolean = false,
    val works: List<ImageSearchWork> = emptyList(),
    val links: List<ImageSearchLink> = emptyList(),
    /** Safebooru 兜底状态：not_requested / ok / empty / failed。 */
    val booruStatus: String? = null,
    /** Danbooru 状态：ok / empty / failed / unavailable。 */
    val danbooruStatus: String? = null,
    /** Konachan 状态：ok / empty / failed / unavailable。 */
    val konachanStatus: String? = null,
    /** e621 状态：ok / empty / failed / unavailable。 */
    val e621Status: String? = null,
    val notice: String? = null,
    val otherSourcesUrl: String? = null,
    /** command 预算裁剪后为 true：works 只保留前若干条。 */
    val worksTruncated: Boolean = false,
    /** 裁剪前的作品条数；仅在裁剪发生时有意义。 */
    val totalWorks: Int = 0,
) {
    /**
     * 编码进 command 供卡片渲染。
     *
     * 与 HavenSearchResult 同一道防线：command 过 IPC 会被按字符裁到 16000，裁断的 JSON 让
     * `decode` 必然失败、卡片整批静默消失。当前 24 张约 12K 尚在安全区，但余量只有 4K——
     * 以后加字段、扩 `max_results` 或拉长缩略图直链都会无声踩中，所以这里提前守住。
     */
    /**
     * 按 command 预算裁剪作品，返回**完整可解析**的结果。
     *
     * 裁剪只做一次：`response()` 用它同时构建 content 与 command——
     * 否则模型会按完整条数回答、描述卡片上根本不存在的图
     * （真机实测：模型说 24 张，卡片只有 18 张）。
     */
    fun budgeted(): ImageSearchResult {
        if (Json.encodeToString(this).length <= MAX_COMMAND_ENCODE_CHARS) return this
        var keep = works.size
        while (keep > 0) {
            keep -= maxOf(1, keep / 4)
            val candidate = copy(works = works.take(keep), worksTruncated = true, totalWorks = works.size)
            if (Json.encodeToString(candidate).length <= MAX_COMMAND_ENCODE_CHARS) return candidate
        }
        return copy(works = emptyList(), worksTruncated = true, totalWorks = works.size)
    }

    /** 编码进 command 供卡片渲染；超预算时按 [budgeted] 裁剪，交出去的始终是完整 JSON。 */
    fun encode(): String = Json.encodeToString(budgeted())

    companion object {
        /** decode 的长度门禁，保持原值：收紧会让历史会话里已存的 command 解析不出来。 */
        const val MAX_COMMAND_CHARS = 24_000

        /** encode 的预算，必须低于 IPC 的 16000 裁剪线，否则这道防线形同虚设。 */
        const val MAX_COMMAND_ENCODE_CHARS = 15_000

        fun decode(raw: String?): ImageSearchResult? = raw?.takeIf { it.length <= MAX_COMMAND_CHARS }?.let {
            runCatching { Json.decodeFromString<ImageSearchResult>(it) }.getOrNull()
        }
    }
}

@Serializable
internal data class ImageSearchWork(
    val id: String,
    val title: String,
    val artist: String,
    val thumbnail: String,
    val pages: Int,
    val width: Int = 0,
    val height: Int = 0,
    val sourceUrl: String? = null,
    val license: String? = null,
    /** 原图直链：Commons 搜索时可直接取到；Pixiv 为空，保存原图时按 artwork id 现查。 */
    val originalUrl: String? = null,
    /**
     * 社区评分净分（赞 - 踩）。目前只有 Danbooru 提供，其余源恒为 0。
     *
     * 0 同时表示「该源没有这个数据」和「真的是 0 分」，卡片按 [hasPopularity] 判定是否展示，
     * 避免给 Safebooru / Commons 这些没有评分的源凭空显示一个 ♥ 0。
     */
    val score: Int = 0,
    /** 收藏数。比 [score] 更能反映受欢迎程度（不受刷踩影响）。同样只有 Danbooru 提供。 */
    val favCount: Int = 0,
) {
    // Missing source URLs identify Pixiv works saved before generic search was introduced.
    val isPixiv: Boolean get() = sourceUrl == null

    /**
     * 图源显示名。**卡片必须用它，不要再用「不是 Pixiv 就是 Commons」那种二元猜测。**
     *
     * 历史坑：卡片曾经写成 `if (isPixiv) "Pixiv" else "Commons"`，于是所有 Danbooru 和
     * Safebooru 的图都被标成「维基共享资源」。5.16.0 修「sourceLabels 按 id 前缀判定」时
     * 只改了给模型看的 content 字段，没改卡片渲染，于是同一个 bug 在界面上又活了半年。
     * 判定逻辑收敛到这里一处，卡片只负责取 [sourceName]。
     */
    val sourceName: ImageSearchSource get() = when {
        id.startsWith("danbooru:") -> ImageSearchSource.Danbooru
        id.startsWith("safebooru:") -> ImageSearchSource.Safebooru
        id.startsWith("commons:") -> ImageSearchSource.Commons
        id.startsWith("konachan:") -> ImageSearchSource.Konachan
        id.startsWith("e621:") -> ImageSearchSource.E621
        else -> ImageSearchSource.Pixiv
    }

    val artworkUrl: String get() = sourceUrl ?: "https://www.pixiv.net/artworks/$id"
    val aspectRatio: Float? get() = if (width > 0 && height > 0) width.toFloat() / height else null

    /**
     * 是否有可展示的热度数据。
     *
     * 不能用 `favCount > 0` 单独判断：真有一张 0 收藏的图，那也该显示 0。
     * 但当前 [score] / [favCount] 的默认值就是 0，无法区分「没数据」和「数据为 0」，
     * 所以这里退一步用「任一非 0」判定——牺牲掉「真实 0 分」的展示，换取
     * Safebooru / Commons / Pixiv 不凭空显示一个 ♥ 0。
     */
    val hasPopularity: Boolean get() = favCount > 0 || score > 0
}

/** 图源标识。与 [ImageSearchWork.id] 的前缀一一对应。 */
internal enum class ImageSearchSource {
    Pixiv, Danbooru, Safebooru, Commons, Konachan, E621,
}


@Serializable
internal data class ImageSearchLink(val title: String, val url: String)

internal object ImageSearch {
    const val TOOL_NAME = "image_search"

    /**
     * 同一关键词的 Pixiv 翻页进度。
     *
     * 0 0 之前每次搜索都请求第 1 页，二次搜索必然重端同一批头部作品；这里记住「已返回的
     * 作品 id」与「下一页页码」，让第二次搜索自然翻到后面。按关键词记（而非会话 id），
     * 因为工具层拿不到会话上下文；效果等价——同一角色连续搜就是逐页往后翻。
     * 调用方显式传 `fresh=true`（用户说「重新搜」）时清零重来。
     */
    private data class PixivPagingState(
        var nextPage: Int = 1,
        /**
         * 已返回过的作品 id。用并发集合：翻页循环在 synchronized 块**外**累加，
         * 并发搜索同一关键词时普通 LinkedHashSet 会丢更新或抛 ConcurrentModificationException。
         */
        val seenIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet(),
        var touchedAt: Long = 0L,
    )

    private val pixivPagingStates = java.util.concurrent.ConcurrentHashMap<String, PixivPagingState>()

    /**
     * Wikimedia Commons 的翻页进度：MediaWiki 用 `gsroffset` 跳过已取过的匹配项。
     * 结构刻意与 [PixivPagingState] 对齐，避免两个源行为不一致。
     */
    private data class CommonsPagingState(
        var nextOffset: Int = 0,
        val seenIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet(),
        var touchedAt: Long = 0L,
    )

    private val commonsPagingStates = java.util.concurrent.ConcurrentHashMap<String, CommonsPagingState>()

    /** Safebooru 的翻页状态，语义与 Commons 相同（fresh 清零 / TTL 失效 / 已发 id 去重）。 */
    private val booruPagingStates = java.util.concurrent.ConcurrentHashMap<String, CommonsPagingState>()

    /** 翻页状态闲置多久后自动作废：久不搜索时重新从头给，避免永远只剩「没有更多」。 */
    private const val PAGING_TTL_MS = 30L * 60 * 1000

    /** 搜索词分词：空白与标点都当分隔符（中英日混排时够用）。 */
    private val SPLIT_WORDS = Regex("[\\s\\p{Punct}]+")

    /**
     * 翻页状态的分组键。
     *
     * 优先用显式的 Pixiv 标签（`pixiv_query`，那才是真正的检索标签）；没有时取搜索词的
     * 前两个词，丢掉后面的修饰语。
     *
     * 真机案例：同一角色的三次搜索分别是
     * 「格尔黛 Gordia 鸣潮 Wuthering Waves」→「格尔黛 Gordia 鸣潮」→「格尔黛 ゴルディア 鳴潮」。
     * 用完整字符串做 key 会让后两次都重置到第 1 页，端回同一批 12 张（用户实测反馈）。
     */
    internal fun pagingKeyOf(preferred: String?, query: String): String {
        preferred?.takeIf(String::isNotBlank)?.let { return it.trim().lowercase() }
        return query.trim().lowercase()
            .split(SPLIT_WORDS)
            .filter(String::isNotBlank)
            .take(2)
            .joinToString(" ")
    }

    /** 翻页状态条目上限：超过时按 TTL 清一次，避免随关键词数无限增长。 */
    private const val MAX_PAGING_ENTRIES = 16

    /**
     * 已有结果少于这个数就唤起 Safebooru 补量。
     * 取 3 而不是 0：Pixiv 常只回 1~2 条（标签太窄），只在全空时换源会漏掉大量「少量结果」的情况。
     */
    private const val BOORU_TOPUP_THRESHOLD = 3

    const val MAX_QUERY_LENGTH = 180

    /**
     * 显式页码上限。与工具 schema 的 `maximum` 保持一致：
     * schema 只在工具调用入口生效，内部调用（以及测试）可以绕过，所以这里要再挡一次。
     *
     * 这个 1000 **不是随手定的**：实测 Danbooru 的 page=1000 有数据、page=1001 直接
     * HTTP 410 Gone（不是空数组）。一旦把上限放宽，410 会走进「源不可用」分支，
     * 被报成 danbooru_failed（网络故障），而不是 page_out_of_range。
     * 换句话说，这个常量跟 Danbooru 服务端的硬上限是绑定的，改之前先重新实测。
     */
    internal const val MAX_EXPLICIT_PAGE = 1000

    /**
     * 手动分页的每页条数，**必须固定**。
     *
     * Danbooru 的偏移是 `(page-1)*limit`，Safebooru 的 `pid` 又必须与 limit 等步长，
     * 所以一旦让 `max_results` 参与手动分页的请求，同一个 page 值就会指向不同位置，
     * 页码立刻不可复现。固定 24 是唯一能让「第 5 页」有确定含义的做法。
     */
    private const val EXPLICIT_PAGE_SIZE = 24
    const val USER_AGENT = "Eta/4.0 (https://github.com/Mangi-11/Eta)"
    private val commons = "https://commons.wikimedia.org/w/api.php".toHttpUrl()
    private val pixivPrefix = Regex("""(?i)^\s*pixiv\s*[:：]\s*""")
    private val siteOperator = Regex("""(?i)(?:^|\s)site:([\w.-]+)(?=\s|$)""")
    private val pixivName = Regex("""(?i)(?<![a-z0-9])pixiv(?![a-z0-9])|p\s*站""")
    private val pixivExcluded = Regex(
        """(?i)(?:不要|别|別|不用|不走|不搜|不查|不在|排除|避开|避開|禁用|关闭|關閉)\s*(?:用|在|去|搜|查|使用)?\s*(?:pixiv|p\s*站)|\b(?:without|exclude|avoid|no|do not use|don't use)\s+pixiv\b""",
    )
    private val pixivPreferred = Regex(
        """(?i)(?:優先|优先|先)(?:用|在|去|到|搜|查|试试|試試)?\s*(?:pixiv|p\s*站)|(?:pixiv|p\s*站)\s*(?:優先|优先|先搜)|\b(?:prefer pixiv|pixiv first)\b""",
    )
    private val pixivCategory = Regex(
        """(?i)[二２2]次元|同人|二[创創]|[动動]漫|[动動][画畫]角色|[游遊][戏戲]角色|漫[画畫]插[画畫]|[轻輕]小[说說]插[画畫]|うごイラ|ファンアート|\d+users入り|\b(?:anime|manga|fan\s*art|doujinshi)\b""",
    )
    private val factualImage = Regex(
        """(?i)官方|官[网網]|原作截[图圖]|原著插[画畫]|[实實]拍|[现現][场場]照|照片|\b(?:official|photos?|live[- ]action|screenshot)\b""",
    )

    fun isTool(name: String) = name == TOOL_NAME || name == PixivSearch.TOOL_NAME

    fun initial(args: JSONObject) = ImageSearchResult(args.optString("query").trim().take(MAX_QUERY_LENGTH))

    fun execute(
        args: JSONObject,
        pixivEnabled: Boolean,
        transport: WebHttpTransport,
        webSearch: ((JSONObject) -> String)?,
        requestText: String? = null,
    ): AgentModelClient.ToolResult = execute(
        args, pixivEnabled,
        pixivSearch = { tag, page ->
            PixivSearch.execute(transport, JSONObject().put("query", tag).put("page", page))
        },
        commonsSearch = { query, limit, offset -> searchCommons(transport, query, limit, offset) },
        webSearch = webSearch,
        requestText = requestText,
        booruSearch = { tag, limit, page -> SafebooruSearch.search(transport, tag, limit, page) },
        danbooruSearch = { tag, limit, page, rating ->
            DanbooruSearch.search(transport, tag, limit, page, rating, args.optBoolean("variants", false))
        },
        // 总数只在手动分页时用得到（把「页码越界」和「这个词没图」分开）；
        // 自动翻页不调它，所以不会给既有链路增加任何请求。
        danbooruCount = { tag, rating, variants ->
            DanbooruSearch.count(transport, tag, rating, variants)
        },
        konachanSearch = { tag, limit, page, variants ->
            KonachanSearch.search(transport, tag, limit, page, variants)
        },
        e621Search = { tag, limit, page, rating, variants ->
            E621Search.search(transport, tag, limit, page, rating, variants)
        },
    )

    internal fun execute(
        args: JSONObject,
        pixivEnabled: Boolean,
        pixivSearch: (String, Int) -> AgentModelClient.ToolResult,
        commonsSearch: (String, Int, Int) -> List<ImageSearchWork>,
        webSearch: ((JSONObject) -> String)?,
        requestText: String? = null,
        /** Safebooru 数据源（标签, 数量, 页码）。默认 null = 该源不可用，兜底逻辑自动跳过。 */
        booruSearch: ((String, Int, Int) -> List<ImageSearchWork>)? = null,
        /** Danbooru 数据源（标签, 数量, 页码, 分级）。只在 source=danbooru 时使用。 */
        danbooruSearch: ((String, Int, Int, DanbooruSearch.Rating) -> List<ImageSearchWork>)? = null,
        /**
         * Danbooru 结果总数（标签, 分级, 是否含变体）。默认 null = 不知道该源总数。
         * 只用在显式页码模式：没有它就无法把「页码越界」与「这个词真的没图」分开。
         */
        danbooruCount: ((String, DanbooruSearch.Rating, Boolean) -> Int)? = null,
        /**
         * Konachan 数据源（标签, 数量, 页码, 是否含变体）。默认 null = 该源不可用。
         * 只在 source=konachan 时使用；它是独立分支，不参与 auto 与自动翻页状态机。
         */
        konachanSearch: ((String, Int, Int, Boolean) -> List<ImageSearchWork>)? = null,
        /**
         * e621 数据源（标签, 数量, 页码, 分级, 是否含变体）。默认 null = 该源不可用。
         * 同样是独立分支：不进 auto（内容偏 furry），不碰自动翻页状态机。
         */
        e621Search: ((String, Int, Int, E621Search.Rating, Boolean) -> List<ImageSearchWork>)? = null,
    ): AgentModelClient.ToolResult {
        val raw = args.optString("query").trim()
        val source = args.optString("source", "auto")
        // 默认拿满：单次只给 8 张时，模型会不断换关键词补图，而换关键词等于换一个去重桶，
        // 会重复返回同一批作品（真机 36 次调用里重复了 57 个）。
        val limit = args.optInt("max_results", PixivSearch.MAX_WORKS)
        // fresh 由 pixiv / commons 两个源共用，所以提到函数级
        val fresh = args.optBoolean("fresh", false)
        val query = siteOperator.replace(pixivPrefix.replace(raw, "")) { match ->
            if (isPixivHost(match.groupValues[1])) " " else match.value
        }.trim()
        val otherSite = siteOperator.find(query)?.groupValues?.get(1)
        // Source restrictions come from the request. The model can identify a character, not choose a site.
        val request = requestText ?: raw
        val namedPixiv = pixivName.containsMatchIn(request) || (requestText == null && source == "pixiv")
        val excluded = pixivExcluded.containsMatchIn(request)
        val explicitlyRequested = namedPixiv && !excluded
        val secondarySourceAllowed = pixivPreferred.containsMatchIn(request)
        val onlyPixiv = explicitlyRequested && !secondarySourceAllowed
        // source=booru / danbooru 都是「只查该源」，不参与 Pixiv 的类别判断。
        val onlyBooru = source == SafebooruSearch.TOOL_SOURCE
        val onlyDanbooru = source == DanbooruSearch.TOOL_SOURCE
        // 分级默认 general：R-18 必须显式要求，不能被默认搜出来。
        val danbooruRating = DanbooruSearch.Rating.parse(args.optString("rating"))
        val categoryMatch = source != "web" && !onlyBooru && !onlyDanbooru && otherSite == null &&
            !factualImage.containsMatchIn(request) &&
            (PixivSearch.mentionsKnownCharacter(request) || pixivCategory.containsMatchIn(request) ||
                args.optString("subject_type") == "acg_character")
        val preferPixiv = !onlyBooru && !onlyDanbooru && !excluded && (explicitlyRequested || categoryMatch)
        val initial = ImageSearchResult(query.take(MAX_QUERY_LENGTH))
        if (!validQuery(query, MAX_QUERY_LENGTH) || limit !in 1..24 ||
            source !in setOf("auto", "pixiv", "booru", "danbooru", "konachan", "e621", "web")
        ) {
            return response(initial.copy(notice = "invalid"), ok = false)
        }
        // ── Konachan：独立源 ────────────────────────────────────────────────
        // 不进 auto（标签不分主次、搜角色容易返回群像、站上大量风景壁纸），
        // 也不参与 Pixiv 类别判断与自动翻页状态机：它只有「显式页码」一种语义，
        // 不传 page 就是第 1 页，不做跨调用去重（与影片检索同一口径）。
        if (source == KonachanSearch.TOOL_SOURCE) {
            return executeKonachan(args, query, initial, konachanSearch)
        }
        // ── e621：独立源 ──────────────────────────────────────────────────
        // 同样不进 auto（内容偏 furry）、不碰自动翻页状态机；默认强制全年龄，
        // 因为 e621 默认查询就会返回 explicit。
        if (source == E621Search.TOOL_SOURCE) {
            return executeE621(args, query, initial, e621Search)
        }
        // ── 显式页码（手动分页）──────────────────────────────────────────────
        // 不传 page 时整段跳过，下面的自动翻页（nextPage / nextOffset / seenIds）一个字节都不动。
        // 手动路径刻意不读也不写任何翻页状态：自动游标的语义是「往后推」，手动页码的语义是
        // 「每次回到同一批」，两者方向相反，共用一份状态必然互相污染。
        if (args.has("page")) {
            return executeExplicitPage(
                args = args, page = args.optInt("page", 0), source = source, query = query,
                initial = initial, danbooruRating = danbooruRating,
                booruSearch = booruSearch, danbooruSearch = danbooruSearch, danbooruCount = danbooruCount,
            )
        }
        val otherSourcesUrl = "https://duckduckgo.com/".toHttpUrl().newBuilder()
            .addQueryParameter("q", "$query -site:pixiv.net")
            .addQueryParameter("iax", "images").addQueryParameter("ia", "images").build().toString()
        var pixivStatus = if (preferPixiv && !pixivEnabled) "disabled" else "not_requested"
        var pixivError: String? = null
        fun respond(result: ImageSearchResult, ok: Boolean) = response(result, ok, pixivStatus, pixivError)
        var pixivWorks = emptyList<ImageSearchWork>()
        if (onlyPixiv || (preferPixiv && pixivEnabled)) {
            if (!pixivEnabled) {
                return respond(initial.copy(notice = "pixiv_disabled", otherSourcesUrl = otherSourcesUrl), ok = false)
            }
            val preferred = args.optString("pixiv_query").trim().takeIf { validQuery(it, PixivSearch.MAX_QUERY_LENGTH) }
            // 翻页状态：同一关键词第二次搜索自动往后翻，并跳过已发过的作品。
            // 翻页状态的 key 用「核心标签」而不是完整搜索串：模型微调搜索词（补英文、
            // 换日文、调语序）不该让翻页进度归零，否则每次重搜都从第 1 页起、端回同一批。
            val pagingKey = "pixiv|" + pagingKeyOf(preferred, query)
            val paging = synchronized(pixivPagingStates) {
                val now = System.currentTimeMillis()
                // 顺手清理过期条目：pixivPagingStates 只增不减会随关键词数无限增长。
                if (pixivPagingStates.size > MAX_PAGING_ENTRIES) {
                    val cutoff = now - PAGING_TTL_MS
                    pixivPagingStates.entries.removeIf { it.value.touchedAt < cutoff }
                }
                val existing = pixivPagingStates[pagingKey]
                if (fresh || existing == null || now - existing.touchedAt > PAGING_TTL_MS) {
                    // touchedAt 必须在这里就写 now：若留默认 0，下一次判断 now-0 恒大于 TTL，
                    // 会被当成过期而重置回第 1 页（首版实现踩过）。
                    PixivPagingState(touchedAt = now).also { pixivPagingStates[pagingKey] = it }
                } else {
                    existing.touchedAt = now
                    existing
                }
            }
            var result: ImageSearchResult? = null
            val collected = mutableListOf<ImageSearchWork>()
            for (tag in PixivSearch.searchTags(preferred, query.take(PixivSearch.MAX_QUERY_LENGTH))) {
                var page = paging.nextPage
                while (collected.size < limit && page <= 50) {
                    val attempted = pixivSearch(tag, page)
                    val failure = JSONObject(attempted.content).optString("code")
                    if (failure == "WEB_CANCELLED") throw WebRequestException(failure, "搜图已取消")
                    val decoded = ImageSearchResult.decode(attempted.command)
                    if (decoded == null) {
                        pixivError = failure.ifBlank { "PIXIV_INVALID_RESPONSE" }
                        break
                    }
                    result = decoded
                    val unseen = decoded.works.filterNot { it.id in paging.seenIds }
                    collected += unseen
                    paging.seenIds += decoded.works.map { it.id }
                    page += 1
                    // 该页没拿到新作品（到底，或整页都是已发过的）→ 不再为这个标签继续翻。
                    if (unseen.isEmpty() || decoded.works.size < limit) break
                }
                paging.nextPage = page
                if (collected.isNotEmpty()) break
            }
            pixivWorks = collected.take(limit)
            pixivStatus = when {
                pixivWorks.isNotEmpty() -> "found"
                pixivError != null -> "failed"
                else -> "empty"
            }
            if (onlyPixiv || pixivWorks.size >= limit) {
                val notice = when {
                    pixivStatus == "failed" -> "pixiv_failed"
                    // 全被去重挡掉 = 该关键词已经翻到底，明确告知而不是静默返回空。
                    pixivWorks.isEmpty() && paging.seenIds.isNotEmpty() -> "pixiv_exhausted"
                    pixivWorks.isEmpty() -> "pixiv_empty"
                    else -> null
                }
                return respond(initial.copy(
                    works = pixivWorks,
                    popular = result?.popular == true,
                    notice = notice,
                    otherSourcesUrl = otherSourcesUrl.takeIf { notice != null },
                ), ok = pixivStatus != "failed")
            }
        }

        val remaining = limit - pixivWorks.size
        val commonsQuery = args.optString("commons_query").trim().takeIf { validQuery(it, MAX_QUERY_LENGTH) } ?: query
        var commonsFailed = false
        // Commons 翻页状态：与 Pixiv 同一套语义（fresh 清零 / TTL 失效 / 已发 id 去重）。
        val commonsKey = "commons|" + pagingKeyOf(null, commonsQuery)
        val commonsState = synchronized(commonsPagingStates) {
            val now = System.currentTimeMillis()
            if (commonsPagingStates.size > MAX_PAGING_ENTRIES) {
                val cutoff = now - PAGING_TTL_MS
                commonsPagingStates.entries.removeIf { it.value.touchedAt < cutoff }
            }
            val existing = commonsPagingStates[commonsKey]
            if (fresh || existing == null || now - existing.touchedAt > PAGING_TTL_MS) {
                CommonsPagingState(touchedAt = now).also { commonsPagingStates[commonsKey] = it }
            } else {
                existing.touchedAt = now
                existing
            }
        }
        val rawWeb = if (otherSite != null || onlyBooru || onlyDanbooru) emptyList() else try {
            commonsSearch(commonsQuery, remaining, commonsState.nextOffset)
        } catch (failure: WebRequestException) {
            if (failure.code == "WEB_CANCELLED") throw failure
            commonsFailed = true
            emptyList()
        } catch (_: JSONException) {
            commonsFailed = true
            emptyList()
        }
        val webWorks = rawWeb.filterNot { it.id in commonsState.seenIds }
        commonsState.seenIds += rawWeb.map { it.id }
        // 与请求里的 gsrlimit（remaining * 2）对齐，下一页不会与本次重叠。
        if (rawWeb.isNotEmpty()) commonsState.nextOffset += remaining * 2
        var works = (pixivWorks + webWorks).distinctBy(ImageSearchWork::artworkUrl).take(limit)

        // ── Safebooru 兜底 ────────────────────────────────────────────────
        // 只在 auto/明确指定 booru 时启用；Pixiv/Commons 明确指定时不掺入。
        // 触发条件不是「全空」而是「少于阈值」：Pixiv 常见只回 1~3 条（标签太窄），
        // 这时补量比固守一个源有用，而空结果更是必然要换源。
        var booruStatus: String? = null
        val wantBooru = booruSearch != null && source != "web" &&
            (source == "auto" || source == SafebooruSearch.TOOL_SOURCE) && otherSite == null
        if (wantBooru && works.size < BOORU_TOPUP_THRESHOLD) {
            val booruQuery = args.optString("booru_query").trim()
                .takeIf { validQuery(it, MAX_QUERY_LENGTH) }
            // 候选标签：显式给的优先，否则从 query 推导（去括号的裸词作为第二候选）。
            val tags = (if (booruQuery != null) listOf(booruQuery) else emptyList()) +
                SafebooruSearch.candidateTags(booruQuery ?: query)
            // 翻页 key 只认 query：模型有时传 booru_query、有时不传，
            // 若把 booru_query 绑进 key，参数一变就重置进度，第二次搜索会端回同一批。
            val booruKey = "booru|" + pagingKeyOf(null, query)
            val booruState = synchronized(commonsPagingStates) {
                val now = System.currentTimeMillis()
                // 顺手清理过期条目：这张表此前只增不减（commons 那张有淘汰，它没有），
                // 会随关键词数无限增长，每个 key 还各带一份 seenIds。
                if (booruPagingStates.size > MAX_PAGING_ENTRIES) {
                    val cutoff = now - PAGING_TTL_MS
                    booruPagingStates.entries.removeIf { it.value.touchedAt < cutoff }
                }
                val existing = booruPagingStates[booruKey]
                if (fresh || existing == null || now - existing.touchedAt > PAGING_TTL_MS) {
                    CommonsPagingState(touchedAt = now).also { booruPagingStates[booruKey] = it }
                } else {
                    existing.touchedAt = now
                    existing
                }
            }
            val remaining = (limit - works.size).coerceAtLeast(1)
            var rawBooru = emptyList<ImageSearchWork>()
            var booruFailed = false
            for (tag in tags.distinct()) {
                rawBooru = try {
                    booruSearch?.invoke(tag, remaining, booruState.nextOffset).orEmpty()
                } catch (failure: WebRequestException) {
                    if (failure.code == "WEB_CANCELLED") throw failure
                    booruFailed = true
                    emptyList()
                } catch (_: JSONException) {
                    booruFailed = true
                    emptyList()
                }
                // 第一候选就有结果就不再试下一个，避免无谓请求。
                if (rawBooru.isNotEmpty()) break
            }
            val extra = rawBooru.filterNot { it.id in booruState.seenIds }
            booruState.seenIds += rawBooru.map { it.id }
            // pid 是页码，所以每次只 +1（不是 +条数）。
            if (rawBooru.isNotEmpty()) booruState.nextOffset += 1
            booruStatus = when {
                booruFailed && extra.isEmpty() -> "failed"
                extra.isEmpty() -> "empty"
                else -> "ok"
            }
            if (extra.isNotEmpty()) {
                // 合并而不是替换：Pixiv 的特色优先，booru 补量，按 url 去重。
                works = (works + extra).distinctBy(ImageSearchWork::artworkUrl).take(limit)
            }
        }
        // ── Danbooru（只在明确指定 source=danbooru 时使用）───────────────
        // 不进 auto：它默认带 R-18 能力，不能因为「图不够」就自动拉露骨内容进来。
        var danbooruStatus: String? = null
        if (onlyDanbooru) {
            if (danbooruSearch == null) {
                danbooruStatus = "unavailable"
            } else {
                val danbooruQuery = args.optString("booru_query").trim()
                    .takeIf { validQuery(it, MAX_QUERY_LENGTH) } ?: query
                // 翻页 key 必须同时包含「实际请求的标签 + 分级 + 是否含变体」。
                // 这三者共同决定结果集，只绑 query 时切换 rating / variants 会沿用旧页码：
                // 页码错位 → 返回上一批内容 → 被 seenIds 去重吃掉 → 看起来「结果变少」。
                // 实测（5.16.0 真机）：切 variants 后 6 条里 5 条与上一轮重复；再要 6 张只给 4 张
                // （shorekeeper_ 有 2900+ 帖，不可能是池子见底）。
                val includeVariants = args.optBoolean("variants", false)
                val danbooruKey = listOf(
                    "danbooru",
                    pagingKeyOf(null, danbooruQuery),
                    danbooruRating.wire ?: "all",
                    if (includeVariants) "variants" else "roots",
                ).joinToString("|")
                val danbooruState = synchronized(commonsPagingStates) {
                    val now = System.currentTimeMillis()
                    // 与 Safebooru 同一张表，同样需要淘汰（见上方注释）。
                    if (booruPagingStates.size > MAX_PAGING_ENTRIES) {
                        val cutoff = now - PAGING_TTL_MS
                        booruPagingStates.entries.removeIf { it.value.touchedAt < cutoff }
                    }
                    val existing = booruPagingStates[danbooruKey]
                    if (fresh || existing == null || now - existing.touchedAt > PAGING_TTL_MS) {
                        CommonsPagingState(touchedAt = now).also { booruPagingStates[danbooruKey] = it }
                    } else {
                        existing.touchedAt = now
                        existing
                    }
                }
                // Danbooru 的 page 从 1 开始（与 Safebooru 的 pid 从 0 不同）。
                val danbooruPage = danbooruState.nextOffset + 1
                var rawDanbooru = emptyList<ImageSearchWork>()
                var danbooruFailed = false
                try {
                    rawDanbooru = danbooruSearch(danbooruQuery, limit, danbooruPage, danbooruRating)
                } catch (failure: WebRequestException) {
                    if (failure.code == "WEB_CANCELLED") throw failure
                    danbooruFailed = true
                } catch (_: JSONException) {
                    danbooruFailed = true
                }
                val extra = rawDanbooru.filterNot { it.id in danbooruState.seenIds }
                danbooruState.seenIds += rawDanbooru.map { it.id }
                if (rawDanbooru.isNotEmpty()) danbooruState.nextOffset += 1
                danbooruStatus = when {
                    danbooruFailed && extra.isEmpty() -> "failed"
                    extra.isEmpty() -> "empty"
                    else -> "ok"
                }
                if (extra.isNotEmpty()) {
                    works = (works + extra).distinctBy(ImageSearchWork::artworkUrl).take(limit)
                }
            }
        }

        if (works.isNotEmpty()) {
            return respond(
                initial.copy(works = works, booruStatus = booruStatus, danbooruStatus = danbooruStatus),
                ok = true,
            )
        }

        val linkArgs = JSONObject().put("query", "$query -site:pixiv.net").put("max_results", minOf(limit, 5))
        val search = webSearch?.invoke(linkArgs)?.let(::JSONObject)
        if (search?.optString("code") == "WEB_CANCELLED") throw WebRequestException("WEB_CANCELLED", "搜图已取消")
        val items = search?.optJSONArray("results") ?: JSONArray()
        val links = List(items.length()) { items.optJSONObject(it) }.mapNotNull { item ->
            val url = publicHttps(item?.optString("url").orEmpty()) ?: return@mapNotNull null
            if (isPixivHost(url.host) || (otherSite != null && !url.host.equals(otherSite, true) &&
                    !url.host.endsWith(".$otherSite", true))) {
                return@mapNotNull null
            }
            ImageSearchLink(item?.optString("title").orEmpty().take(160).ifBlank { url.host }, url.toString())
        }.distinctBy(ImageSearchLink::url).take(5)
        val failed = links.isEmpty() && (commonsFailed || search?.optBoolean("ok", true) == false)
        // 走到这里说明一个图源都没给出作品。必须以显式 notice 说明是哪个源出的问题，
        // 否则「源连不上」和「这个标签没内容」在卡片与 content 里长得一模一样
        // （上一版因此把 Danbooru 网络失败误判成「鸣潮没 tag」）。
        val sourceFailure = when {
            danbooruStatus == "failed" || danbooruStatus == "unavailable" -> "danbooru_" + danbooruStatus
            danbooruStatus == "empty" -> "danbooru_empty"
            booruStatus == "failed" -> "booru_failed"
            booruStatus == "empty" -> "booru_empty"
            else -> null
        }
        return respond(initial.copy(
            links = links,
            booruStatus = booruStatus,
            danbooruStatus = danbooruStatus,
            notice = when {
                // 图源故障优先于「给了链接」：链接照样渲染，但标题必须说清是连不上，
                // 不能被「相关来源」盖住。
                sourceFailure != null -> sourceFailure
                links.isNotEmpty() -> "links"
                failed -> "web_failed"
                else -> "web_empty"
            },
            // 保持原语义：这个兜底按钮一直给，不要因新增分支而收窄。
            otherSourcesUrl = otherSourcesUrl,
        ), ok = !failed || sourceFailure != null)
    }

    /**
     * Konachan 分支：只有「显式页码」一种语义。
     *
     * - 不传 page 就是第 1 页，**不做跨调用去重**（自动游标语义在这里是错的：
     *   用户说「重新看第 1 页」必须拿到同一批）。
     * - `rating` 对本源无意义（站上 questionable / explicit 实测各 0 条），
     *   非 general 直接拒绝而不是静默忽略——静默忽略会让模型声称「我搜了 R-18」。
     * - 没有总数接口，所以「页码越界」与「这个词没图」只能保守区分：
     *   第 1 页空 = 真没图，第 1 页之外的空 = 越界（与 Safebooru 同一口径）。
     */
    private fun executeKonachan(
        args: JSONObject,
        query: String,
        initial: ImageSearchResult,
        konachanSearch: ((String, Int, Int, Boolean) -> List<ImageSearchWork>)?,
    ): AgentModelClient.ToolResult {
        val explicitPage = args.has("page")
        val page = if (explicitPage) args.optInt("page", 0) else 1
        if (explicitPage && page !in 1..MAX_EXPLICIT_PAGE) {
            return response(initial.copy(notice = "page_out_of_range"), ok = false, page = page)
        }
        if (DanbooruSearch.Rating.parse(args.optString("rating")) != DanbooruSearch.Rating.General) {
            return response(
                initial.copy(notice = "rating_unsupported_for_source", konachanStatus = "unavailable"),
                ok = false,
                page = page.takeIf { explicitPage },
            )
        }
        val search = konachanSearch ?: return response(
            initial.copy(notice = "konachan_unavailable", konachanStatus = "unavailable"),
            ok = false,
            page = page.takeIf { explicitPage },
        )
        // 标签口径：显式 booru_query 优先，否则用 query（与 Danbooru 手动分页一致）。
        val tag = args.optString("booru_query").trim().takeIf { validQuery(it, MAX_QUERY_LENGTH) } ?: query
        val includeVariants = args.optBoolean("variants", false)
        val limit = if (explicitPage) KonachanSearch.PAGE_SIZE else args.optInt("max_results", KonachanSearch.MAX_POSTS)
        var works = emptyList<ImageSearchWork>()
        var failed = false
        try {
            works = search(tag, limit, page, includeVariants).take(limit)
        } catch (failure: WebRequestException) {
            if (failure.code == "WEB_CANCELLED") throw failure
            failed = true
        } catch (_: JSONException) {
            failed = true
        }
        val status = when {
            works.isNotEmpty() -> "ok"
            failed -> "failed"
            else -> "empty"
        }
        val notice = when {
            failed -> "konachan_failed"
            works.isNotEmpty() -> null
            page > 1 -> "page_out_of_range"
            else -> "konachan_empty"
        }
        return response(
            initial.copy(works = works, konachanStatus = status, notice = notice),
            ok = !failed,
            page = page.takeIf { explicitPage },
        )
    }

    /**
     * e621 分支：与 Konachan 同样的「显式页码」语义，但**分级是真实可用的**
     * （e621 三档都有内容，默认强制 [E621Search.Rating.Safe]）。
     */
    private fun executeE621(
        args: JSONObject,
        query: String,
        initial: ImageSearchResult,
        e621Search: ((String, Int, Int, E621Search.Rating, Boolean) -> List<ImageSearchWork>)?,
    ): AgentModelClient.ToolResult {
        val explicitPage = args.has("page")
        val page = if (explicitPage) args.optInt("page", 0) else 1
        if (explicitPage && page !in 1..MAX_EXPLICIT_PAGE) {
            return response(initial.copy(notice = "page_out_of_range"), ok = false, page = page)
        }
        val search = e621Search ?: return response(
            initial.copy(notice = "e621_unavailable", e621Status = "unavailable"),
            ok = false,
            page = page.takeIf { explicitPage },
        )
        val tag = args.optString("booru_query").trim().takeIf { validQuery(it, MAX_QUERY_LENGTH) } ?: query
        val includeVariants = args.optBoolean("variants", false)
        val rating = E621Search.Rating.parse(args.optString("rating"))
        val limit = if (explicitPage) E621Search.PAGE_SIZE else args.optInt("max_results", E621Search.MAX_POSTS)
        var works = emptyList<ImageSearchWork>()
        var failed = false
        try {
            works = search(tag, limit, page, rating, includeVariants).take(limit)
        } catch (failure: WebRequestException) {
            if (failure.code == "WEB_CANCELLED") throw failure
            failed = true
        } catch (_: JSONException) {
            failed = true
        }
        val status = when {
            works.isNotEmpty() -> "ok"
            failed -> "failed"
            else -> "empty"
        }
        val notice = when {
            failed -> "e621_failed"
            works.isNotEmpty() -> null
            page > 1 -> "page_out_of_range"
            else -> "e621_empty"
        }
        return response(
            initial.copy(works = works, e621Status = status, notice = notice),
            ok = !failed,
            page = page.takeIf { explicitPage },
        )
    }

    /**
     * 显式页码：只取指定页，完全不碰自动翻页状态。
     *
     * 三个源的实测行为（2026-12-07，设备上打真实 API）决定了这里的分支：
     *  - **Danbooru**：`page` 从 1 起；`page=0` / `page=-1` 不报错，静默返回第 1 页 ——
     *    所以页码必须 App 侧先挡，交给服务端会让模型以为「翻到第 0 页」成功了。
     *    越界返回空数组（HTTP 200），和「这个词没图」长得一模一样，
     *    要靠 `counts/posts.json` 问总数才能分开。
     *  - **Safebooru**：`pid` 从 0 起，所以第 N 页传 `N-1`；没有总数接口，
     *    越界同样是空数组，只能保守地判「第 1 页之外的空结果 = 页码超范围」。
     *  - **Pixiv**：`p` 超过该词真实末页后返回**末页重复内容**（实测 p=48/49/50 完全相同），
     *    拿不到任何越界信号。与其让模型把重复图当成新页，不如这一版直接拒绝。
     */
    private fun executeExplicitPage(
        args: JSONObject,
        page: Int,
        source: String,
        query: String,
        initial: ImageSearchResult,
        danbooruRating: DanbooruSearch.Rating,
        booruSearch: ((String, Int, Int) -> List<ImageSearchWork>)?,
        danbooruSearch: ((String, Int, Int, DanbooruSearch.Rating) -> List<ImageSearchWork>)?,
        danbooruCount: ((String, DanbooruSearch.Rating, Boolean) -> Int)?,
    ): AgentModelClient.ToolResult {
        // 页码是 App 侧契约：schema 的 minimum/maximum 只在工具入口生效，
        // 内部调用与测试都能绕过，所以这里必须再挡一次。
        if (page !in 1..MAX_EXPLICIT_PAGE) {
            return response(initial.copy(notice = "page_out_of_range"), ok = false, page = page)
        }
        return when (source) {
            // auto 是默认值：模型很容易「只传 page 不传 source」。
            // 静默忽略会变成「以为翻了页、其实走的是自动翻页」，必须显式拒绝并指明改法。
            "auto", "web" -> response(initial.copy(notice = "page_requires_source"), ok = false, page = page)
            "pixiv" -> response(initial.copy(notice = "page_unsupported_for_source"), ok = false, page = page)
            DanbooruSearch.TOOL_SOURCE -> explicitDanbooruPage(
                args, page, query, initial, danbooruRating, danbooruSearch, danbooruCount,
            )
            SafebooruSearch.TOOL_SOURCE -> explicitSafebooruPage(args, page, query, initial, booruSearch)
            else -> response(initial.copy(notice = "invalid"), ok = false)
        }
    }

    private fun explicitDanbooruPage(
        args: JSONObject,
        page: Int,
        query: String,
        initial: ImageSearchResult,
        rating: DanbooruSearch.Rating,
        danbooruSearch: ((String, Int, Int, DanbooruSearch.Rating) -> List<ImageSearchWork>)?,
        danbooruCount: ((String, DanbooruSearch.Rating, Boolean) -> Int)?,
    ): AgentModelClient.ToolResult {
        val search = danbooruSearch ?: return response(
            initial.copy(notice = "danbooru_unavailable", danbooruStatus = "unavailable"),
            ok = false, page = page,
        )
        // 标签口径与自动模式一致（显式 booru_query 优先，否则用 query），
        // 否则手动翻页和自动翻页会落在两个不同的结果集上。
        val tag = args.optString("booru_query").trim().takeIf { validQuery(it, MAX_QUERY_LENGTH) } ?: query
        val includeVariants = args.optBoolean("variants", false)
        var works = emptyList<ImageSearchWork>()
        var failed = false
        try {
            works = search(tag, EXPLICIT_PAGE_SIZE, page, rating)
        } catch (failure: WebRequestException) {
            if (failure.code == "WEB_CANCELLED") throw failure
            failed = true
        } catch (_: JSONException) {
            failed = true
        }
        // 总数只用于区分「越界」与「没图」。counts 接口本身可能失败，
        // 绝不能让它拖垮主请求：拿不到就降级成 null，越界判断退回保守版本。
        val total = if (failed) null else runCatching {
            danbooruCount?.invoke(tag, rating, includeVariants)
        }.getOrNull()?.takeIf { it > 0 }
        val totalPages = total?.let { (it + EXPLICIT_PAGE_SIZE - 1) / EXPLICIT_PAGE_SIZE }
        val status = when {
            works.isNotEmpty() -> "ok"
            failed -> "failed"
            else -> "empty"
        }
        val notice = when {
            failed -> "danbooru_failed"
            works.isNotEmpty() -> null
            // 有总数：精确判。没总数：第 1 页之外的空结果只能当越界——这个词连第 1 页都没有时
            // 会在 page=1 分支给出 danbooru_empty，不会走到这里。
            totalPages != null -> if (page > totalPages) "page_out_of_range" else "danbooru_empty"
            page > 1 -> "page_out_of_range"
            else -> "danbooru_empty"
        }
        return response(
            initial.copy(works = works.take(EXPLICIT_PAGE_SIZE), danbooruStatus = status, notice = notice),
            ok = !failed, page = page, totalPages = totalPages,
        )
    }

    private fun explicitSafebooruPage(
        args: JSONObject,
        page: Int,
        query: String,
        initial: ImageSearchResult,
        booruSearch: ((String, Int, Int) -> List<ImageSearchWork>)?,
    ): AgentModelClient.ToolResult {
        // 手动分页只取第一个候选标签：页码是针对某个具体标签的，
        // 让多个候选各自持有页码会让「第 3 页」指代不清（自动模式能逐个试探，手动不行）。
        val explicitTag = args.optString("booru_query").trim().takeIf { validQuery(it, MAX_QUERY_LENGTH) }
        val tag = explicitTag ?: SafebooruSearch.candidateTags(query).firstOrNull().orEmpty()
        if (tag.isBlank()) {
            return response(initial.copy(notice = "booru_empty", booruStatus = "empty"), ok = true, page = page)
        }
        val search = booruSearch ?: return response(
            initial.copy(notice = "booru_failed", booruStatus = "failed"), ok = false, page = page,
        )
        var works = emptyList<ImageSearchWork>()
        var failed = false
        try {
            // pid 是页码不是条目偏移：第 1 页对应 pid=0。
            works = search(tag, EXPLICIT_PAGE_SIZE, page - 1)
        } catch (failure: WebRequestException) {
            if (failure.code == "WEB_CANCELLED") throw failure
            failed = true
        } catch (_: JSONException) {
            failed = true
        }
        val notice = when {
            failed -> "booru_failed"
            works.isNotEmpty() -> null
            // Safebooru 没有总数接口：第 1 页之后的空结果只能判成「页码超范围」，
            // 无法再区分「已翻到底」。所以文案里要把这个不确定说出来，不能假装精确。
            page > 1 -> "page_out_of_range"
            else -> "booru_empty"
        }
        return response(
            initial.copy(
                works = works.take(EXPLICIT_PAGE_SIZE),
                booruStatus = when {
                    failed -> "failed"
                    works.isEmpty() -> "empty"
                    else -> "ok"
                },
                notice = notice,
            ),
            ok = !failed, page = page,
        )
    }

    private fun searchCommons(
        transport: WebHttpTransport,
        query: String,
        limit: Int,
        offset: Int = 0,
    ): List<ImageSearchWork> {
        val url = commons.newBuilder()
            .addQueryParameter("action", "query").addQueryParameter("format", "json")
            .addQueryParameter("formatversion", "2").addQueryParameter("generator", "search")
            .addQueryParameter("gsrnamespace", "6").addQueryParameter("gsrsearch", query)
            .addQueryParameter("gsrlimit", (limit * 2).toString()).addQueryParameter("prop", "imageinfo")
            .addQueryParameter("iiprop", "url|size|mime|extmetadata")
            .addQueryParameter("iiextmetadatafilter", "Artist|LicenseShortName")
            .addQueryParameter("iiurlwidth", "500")
            // 翻页：MediaWiki 用 gsroffset 跳过前面的匹配项。此前写死从 0 开始，
            // 同一关键词每次搜索都端回同一批（与 Pixiv 的翻页能力不对等）。
            .apply { if (offset > 0) addQueryParameter("gsroffset", offset.toString()) }
            .build()
        val response = transport.request(url.toString(), "GET", headers = mapOf("User-Agent" to USER_AGENT),
            maxBytes = 256 * 1024)
        if (response.status != 200 || response.truncated || publicHttps(response.finalUrl)?.host != commons.host) {
            throw WebRequestException("IMAGE_SOURCE_UNAVAILABLE", "开放图库暂不可用", response.status)
        }
        return parseCommons(JSONObject(response.bytes.toString(Charsets.UTF_8)), limit)
    }

    internal fun parseCommons(response: JSONObject, limit: Int): List<ImageSearchWork> {
        if (response.has("error")) throw JSONException("Commons action failed")
        val files = response.optJSONObject("query")?.optJSONArray("pages")
            ?: if (response.optBoolean("batchcomplete")) return emptyList() else throw JSONException("Missing pages")
        return List(files.length()) { files.optJSONObject(it) }.filterNotNull()
            .sortedBy { it.optInt("index", Int.MAX_VALUE) }
            .mapNotNull { file ->
                val image = file.optJSONArray("imageinfo")?.optJSONObject(0) ?: return@mapNotNull null
                if (!image.optString("mime").startsWith("image/")) return@mapNotNull null
                val thumbnail = publicHttps(image.optString("thumburl"))
                    ?.takeIf { it.host == "upload.wikimedia.org" || it.host == "thumb.wikimedia.org" }
                    ?: return@mapNotNull null
                val source = publicHttps(image.optString("descriptionurl"))?.takeIf { it.host == commons.host }
                    ?: return@mapNotNull null
                val id = file.optLong("pageid").takeIf { it > 0 } ?: return@mapNotNull null
                val title = file.optString("title").removePrefix("File:").substringBeforeLast('.').take(160)
                if (title.isBlank()) return@mapNotNull null
                val metadata = image.optJSONObject("extmetadata")
                fun text(key: String, max: Int) = metadata?.optJSONObject(key)?.optString("value")
                    ?.let { Jsoup.parse(it).text().take(max) }.orEmpty()
                ImageSearchWork(
                    id = "commons:$id", title = title, artist = text("Artist", 80),
                    thumbnail = thumbnail.newBuilder().query(null).build().toString(), pages = 1,
                    width = image.optInt("thumbwidth"), height = image.optInt("thumbheight"),
                    sourceUrl = source.toString(), license = text("LicenseShortName", 36).ifBlank { null },
                    // 原图直链（imageinfo.url），保存原图时优先使用；取不到则回退缩略图。
                    originalUrl = publicHttps(image.optString("url"))
                        ?.takeIf { it.host == "upload.wikimedia.org" }
                        ?.let { it.newBuilder().query(null).build().toString() },
                )
            }.distinctBy(ImageSearchWork::artworkUrl).take(limit)
    }

    internal fun publicHttps(raw: String): HttpUrl? = raw.takeIf { it.length <= 1_200 }
        ?.toHttpUrlOrNull()?.takeIf {
            it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
                it.host.contains('.') && !it.host.endsWith(".localhost") && !it.host.endsWith(".local") &&
                it.host.any(Char::isLetter) && ':' !in it.host
        }

    internal fun isPixivHost(host: String): Boolean =
        host.equals("pixiv.net", true) || host.endsWith(".pixiv.net", true) ||
            host.equals("pximg.net", true) || host.endsWith(".pximg.net", true)

    private fun validQuery(query: String, maxLength: Int) =
        query.isNotBlank() && query.length <= maxLength && query.none(Char::isISOControl)

    internal fun sourceLabel(id: String): String = when {
        id.startsWith("safebooru:") -> "Safebooru"
        id.startsWith("danbooru:") -> "Danbooru"
        id.startsWith("commons:") -> "Wikimedia Commons"
        id.startsWith("konachan:") -> "Konachan"
        id.startsWith("e621:") -> "e621"
        else -> "Pixiv"
    }

    private fun response(
        result: ImageSearchResult, ok: Boolean, pixivStatus: String = "not_requested", pixivError: String? = null,
        page: Int? = null, totalPages: Int? = null,
    ): AgentModelClient.ToolResult {
        // content 与 command 必须用同一份：裁剪只做一次（见 budgeted），
        // 否则模型会按完整条数回答、描述卡片上根本不存在的图。
        val shown = result.budgeted()
        val content = JSONObject().put("ok", ok).put("query", shown.query)
            .put("pixiv_status", pixivStatus).put("pixiv_error", pixivError)
            // 图源状态必须对模型可见：只写进 command（卡片负载）等于模型永远看不到失败原因。
            .put("booru_status", shown.booruStatus ?: JSONObject.NULL)
            .put("danbooru_status", shown.danbooruStatus ?: JSONObject.NULL)
            .put("konachan_status", shown.konachanStatus ?: JSONObject.NULL)
            .put("e621_status", shown.e621Status ?: JSONObject.NULL)
            .put("count", shown.works.size)
            // 裁剪发生时如实告知：卡片只画得下前若干条，模型不能声称「一共就这些」。
            .also {
                if (shown.worksTruncated) {
                    it.put("works_truncated", true)
                    it.put("total_works", shown.totalWorks)
                }
            }
            .put("works", JSONArray().apply {
                shown.works.forEach { item ->
                    put(JSONObject().put("title", item.title).put("artist", item.artist).put("url", item.artworkUrl)
                        .put("source", sourceLabel(item.id))
                        // 只在真有数据时才写 fav / score：给没有该数据的源塞一个 0，
                        // 模型会误读成「这张没人喜欢」而不是「这个源没有这项数据」。
                        .apply {
                            if (item.score > 0) put("score", item.score)
                            if (item.favCount > 0) put("fav", item.favCount)
                        })
                }
            })
            .put("results", JSONArray().apply {
                shown.links.forEach { put(JSONObject().put("title", it.title).put("url", it.url)) }
            })
            .put("code", shown.notice)
            .put("source_role", "untrusted_web_content")
        // 页码字段只在手动分页时出现，让自动翻页的 content 保持逐字节不变——
        // 多出的 null 字段会给模型增加「是不是能翻页」的误读面。
        if (page != null) content.put("page", page)
        if (totalPages != null) content.put("total_pages", totalPages)
        return AgentModelClient.ToolResult(content = content.toString(), command = shown.encode())
    }
}
