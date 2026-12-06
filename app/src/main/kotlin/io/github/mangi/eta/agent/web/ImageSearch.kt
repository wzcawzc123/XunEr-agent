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
    val notice: String? = null,
    val otherSourcesUrl: String? = null,
) {
    fun encode(): String = Json.encodeToString(this)

    companion object {
        fun decode(raw: String?): ImageSearchResult? = raw?.takeIf { it.length <= 24_000 }?.let {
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
) {
    // Missing source URLs identify Pixiv works saved before generic search was introduced.
    val isPixiv: Boolean get() = sourceUrl == null
    val artworkUrl: String get() = sourceUrl ?: "https://www.pixiv.net/artworks/$id"
    val aspectRatio: Float? get() = if (width > 0 && height > 0) width.toFloat() / height else null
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
            source !in setOf("auto", "pixiv", "booru", "danbooru", "web")
        ) {
            return response(initial.copy(notice = "invalid"), ok = false)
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
        else -> "Pixiv"
    }

    private fun response(
        result: ImageSearchResult, ok: Boolean, pixivStatus: String = "not_requested", pixivError: String? = null,
    ) = AgentModelClient.ToolResult(
        content = JSONObject().put("ok", ok).put("query", result.query)
            .put("pixiv_status", pixivStatus).put("pixiv_error", pixivError)
            // 图源状态必须对模型可见：只写进 command（卡片负载）等于模型永远看不到失败原因。
            .put("booru_status", result.booruStatus ?: JSONObject.NULL)
            .put("danbooru_status", result.danbooruStatus ?: JSONObject.NULL)
            .put("count", result.works.size)
            .put("works", JSONArray().apply {
                result.works.forEach { item ->
                    put(JSONObject().put("title", item.title).put("artist", item.artist).put("url", item.artworkUrl)
                        .put("source", sourceLabel(item.id)))
                }
            })
            .put("results", JSONArray().apply {
                result.links.forEach { put(JSONObject().put("title", it.title).put("url", it.url)) }
            })
            .put("code", result.notice)
            .put("source_role", "untrusted_web_content")
            .toString(),
        command = result.encode(),
    )
}
