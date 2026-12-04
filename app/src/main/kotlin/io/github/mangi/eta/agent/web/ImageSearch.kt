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
        pixivSearch = { PixivSearch.execute(transport, JSONObject().put("query", it)) },
        commonsSearch = { query, limit -> searchCommons(transport, query, limit) },
        webSearch = webSearch,
        requestText = requestText,
    )

    internal fun execute(
        args: JSONObject,
        pixivEnabled: Boolean,
        pixivSearch: (String) -> AgentModelClient.ToolResult,
        commonsSearch: (String, Int) -> List<ImageSearchWork>,
        webSearch: ((JSONObject) -> String)?,
        requestText: String? = null,
    ): AgentModelClient.ToolResult {
        val raw = args.optString("query").trim()
        val source = args.optString("source", "auto")
        val limit = args.optInt("max_results", 8)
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
        val categoryMatch = source != "web" && otherSite == null && !factualImage.containsMatchIn(request) &&
            (PixivSearch.mentionsKnownCharacter(request) || pixivCategory.containsMatchIn(request) ||
                args.optString("subject_type") == "acg_character")
        val preferPixiv = !excluded && (explicitlyRequested || categoryMatch)
        val initial = ImageSearchResult(query.take(MAX_QUERY_LENGTH))
        if (!validQuery(query, MAX_QUERY_LENGTH) || limit !in 1..12 || source !in setOf("auto", "pixiv", "web")) {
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
            var result: ImageSearchResult? = null
            for (tag in PixivSearch.searchTags(preferred, query.take(PixivSearch.MAX_QUERY_LENGTH))) {
                val attempted = pixivSearch(tag)
                val failure = JSONObject(attempted.content).optString("code")
                if (failure == "WEB_CANCELLED") throw WebRequestException(failure, "搜图已取消")
                val decoded = ImageSearchResult.decode(attempted.command)
                if (decoded == null) {
                    pixivError = failure.ifBlank { "PIXIV_INVALID_RESPONSE" }
                    break
                }
                result = decoded
                if (decoded.works.isNotEmpty()) break
            }
            pixivWorks = result?.works?.take(limit).orEmpty()
            pixivStatus = when {
                pixivWorks.isNotEmpty() -> "found"
                pixivError != null -> "failed"
                else -> "empty"
            }
            if (onlyPixiv || pixivWorks.size >= limit) {
                val notice = when {
                    pixivStatus == "failed" -> "pixiv_failed"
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
        val webWorks = if (otherSite != null) emptyList() else try {
            commonsSearch(commonsQuery, remaining)
        } catch (failure: WebRequestException) {
            if (failure.code == "WEB_CANCELLED") throw failure
            commonsFailed = true
            emptyList()
        } catch (_: JSONException) {
            commonsFailed = true
            emptyList()
        }
        val works = (pixivWorks + webWorks).distinctBy(ImageSearchWork::artworkUrl).take(limit)
        if (works.isNotEmpty()) return respond(initial.copy(works = works), ok = true)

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
        return respond(initial.copy(
            links = links,
            notice = when {
                links.isNotEmpty() -> "links"
                failed -> "web_failed"
                else -> "web_empty"
            },
            otherSourcesUrl = otherSourcesUrl,
        ), ok = !failed)
    }

    private fun searchCommons(transport: WebHttpTransport, query: String, limit: Int): List<ImageSearchWork> {
        val url = commons.newBuilder()
            .addQueryParameter("action", "query").addQueryParameter("format", "json")
            .addQueryParameter("formatversion", "2").addQueryParameter("generator", "search")
            .addQueryParameter("gsrnamespace", "6").addQueryParameter("gsrsearch", query)
            .addQueryParameter("gsrlimit", (limit * 2).toString()).addQueryParameter("prop", "imageinfo")
            .addQueryParameter("iiprop", "url|size|mime|extmetadata")
            .addQueryParameter("iiextmetadatafilter", "Artist|LicenseShortName")
            .addQueryParameter("iiurlwidth", "500").build()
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

    private fun response(
        result: ImageSearchResult, ok: Boolean, pixivStatus: String = "not_requested", pixivError: String? = null,
    ) = AgentModelClient.ToolResult(
        content = JSONObject().put("ok", ok).put("query", result.query)
            .put("pixiv_status", pixivStatus).put("pixiv_error", pixivError)
            .put("count", result.works.size)
            .put("works", JSONArray().apply {
                result.works.forEach { item ->
                    put(JSONObject().put("title", item.title).put("artist", item.artist).put("url", item.artworkUrl)
                        .put("source", if (item.isPixiv) "Pixiv" else "Wikimedia Commons"))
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
