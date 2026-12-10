/*
 * 移植自 FvcJier/Eta_FJ（https://github.com/FvcJier/Eta_FJ）
 * 原作者：FvcJier（基于 Mangi-11/Eta，GPL-3.0）
 * 二改：是你吗薰儿
 */
package io.github.mangi.eta.agent.web

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Read the same anonymous, general-audience recommendations as the public tag search. */
internal object PixivSearch {
    const val TOOL_NAME = "pixiv_search"
    const val SITE = "https://www.pixiv.net/"
    const val MAX_QUERY_LENGTH = 100
    /** 单次搜索最多返回的作品数；同时是 `max_results` 的默认值与上限。 */
    internal const val MAX_WORKS = 24

    /** Pixiv 搜索翻页上限：防御性钳制，避免异常参数把页码推到很远。 */
    private const val MAX_PAGE = 50
    private val idPattern = Regex("[0-9]{1,16}")
    private val site = requireNotNull(SITE.toHttpUrlOrNull())
    private val huTaoName = Regex("""(?i)(?<![黑山野])胡桃(?![木仁树樹夹夾油]|[种種]子)|フータオ|\bhu[ -]+tao\b""")
    private val huTaoTag = Regex("""(?i)(?:胡桃|フータオ|hu[ -]+tao)(?:\s*[（(]\s*(?:原神|genshin(?: impact)?)\s*[）)])?""")
    private val mikuName = Regex("""(?i)初音未[来來]|初音ミク|\bhatsune miku\b""")
    private val walnutContext = Regex("""核桃|[坚堅]果|果[实實]|胡桃的[果叶葉]""")
    private val qualifiedTag = Regex("""^([^()（）]+?)\s*[（(]([^()（）]+)[）)]$""")

    internal fun mentionsKnownCharacter(request: String): Boolean =
        mikuName.containsMatchIn(request) || huTaoName.containsMatchIn(request) &&
            !walnutContext.containsMatchIn(request)

    internal fun searchTags(preferred: String?, query: String): List<String> {
        val tags = listOfNotNull(preferred, query).map { tag ->
            when {
                huTaoTag.matches(tag) -> "フータオ"
                mikuName.matches(tag) -> "初音ミク"
                else -> tag
            }
        }.distinct()
        val first = tags.first()
        val alternative = qualifiedTag.matchEntire(first)?.let { match ->
            "${match.groupValues[1].trim()} ${match.groupValues[2].trim()}"
        }
        return listOfNotNull(first, alternative ?: tags.getOrNull(1)).distinct()
    }

    fun execute(transport: WebHttpTransport, args: JSONObject): AgentModelClient.ToolResult {
        val query = args.optString("query").trim()
        if (query.isBlank() || query.length > MAX_QUERY_LENGTH || query.any(Char::isISOControl)) {
            return failure("INVALID_ARGUMENT", "请提供 1 到 $MAX_QUERY_LENGTH 个字符的作品关键词")
        }
        // 页码由调用方控制：同一关键词连续搜索时递增，翻到后面的作品而不是重端同一批。
        val page = args.optInt("page", 1).coerceIn(1, MAX_PAGE)
        val url = site.newBuilder().addPathSegments("ajax/search/illustrations").addPathSegment(query)
            .addQueryParameter("word", query).addQueryParameter("mode", "safe")
            .addQueryParameter("type", "illust").addQueryParameter("p", page.toString()).build()
        return try {
            val response = transport.request(url.toString(), "GET", headers = mapOf("Referer" to SITE))
            if (response.status != 200 || response.truncated ||
                response.finalUrl.toHttpUrlOrNull()?.host != site.host
            ) return failure("PIXIV_UNAVAILABLE", "Pixiv 搜图暂不可用（HTTP ${response.status}）")
            val result = parse(query, JSONObject(response.bytes.toString(Charsets.UTF_8)))
            val content = JSONObject().put("ok", true).put("query", query)
                .put("count", result.works.size).put("popular_preview", result.popular)
                .put("works", JSONArray().apply {
                    result.works.forEach { work ->
                        put(JSONObject().put("title", work.title).put("artist", work.artist)
                            .put("url", work.artworkUrl).put("pages", work.pages))
                    }
                })
            AgentModelClient.ToolResult(content = content.toString(), command = result.encode())
        } catch (failure: WebRequestException) {
            failure(failure.code, failure.message.orEmpty())
        } catch (_: org.json.JSONException) {
            failure("PIXIV_INVALID_RESPONSE", "Pixiv 返回的搜索结果无法读取")
        }
    }

    fun parse(query: String, response: JSONObject): ImageSearchResult {
        if (response.optBoolean("error")) throw org.json.JSONException("Pixiv rejected the search")
        val body = response.getJSONObject("body")
        val popular = body.optJSONObject("popular")
        val permanent = popular?.optJSONArray("permanent")
        val recent = popular?.optJSONArray("recent")
        val results = body.getJSONObject("illust").getJSONArray("data")
        val featured = works(permanent, recent)
        val combined = (featured + works(results)).distinctBy(ImageSearchWork::id).take(MAX_WORKS)
        return ImageSearchResult(query, featured.isNotEmpty(), combined)
    }

    fun artworkApi(id: String): HttpUrl? = id.takeIf(idPattern::matches)?.let {
        site.newBuilder().addPathSegments("ajax/illust").addPathSegment(it).build()
    }

    fun imageUrl(raw: String): HttpUrl? = raw.toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.host == "i.pximg.net" && it.port == 443 &&
            it.username.isEmpty() && it.password.isEmpty() && raw.length <= 400
    }

    private fun works(vararg lists: JSONArray?): List<ImageSearchWork> = lists.asSequence()
        .filterNotNull()
        .flatMap { array -> (0 until array.length()).asSequence().mapNotNull(array::optJSONObject) }
        .mapNotNull { item ->
            val id = item.optString("id")
            val thumbnail = imageUrl(item.optString("url"))
            val title = item.optString("title").trim()
            if (!idPattern.matches(id) || thumbnail == null || title.isBlank() ||
                item.optInt("xRestrict", -1) != 0 || item.optInt("illustType", -1) != 0 ||
                item.optBoolean("isMasked") || item.optBoolean("isUnlisted")
            ) return@mapNotNull null
            // Public search returns square crops. Request the matching aspect-preserving preview.
            val preview = thumbnail.toString().replace("/250x250_80_a2/", "/540x540_70/")
                .replace("_square1200.", "_master1200.")
            ImageSearchWork(id, title.take(160), item.optString("userName").trim().take(100),
                preview, item.optInt("pageCount", 1).coerceAtLeast(1),
                width = item.optInt("width").coerceAtLeast(0),
                height = item.optInt("height").coerceAtLeast(0))
        }.distinctBy(ImageSearchWork::id).take(MAX_WORKS).toList()

    private fun failure(code: String, message: String) = AgentModelClient.ToolResult(
        content = JSONObject().put("ok", false).put("code", code).put("message", message).toString(),
    )
}
