package io.github.mangi.eta.agent.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * HavenSearch 的纯函数契约。
 *
 * 不测 execute()：它需要真实的 WebHttpTransport，项目没有该层的 mock 基础设施；
 * 网络外的全部判定（白名单、解析、URL 构造、content 契约）都在这里锁住。
 */
class HavenSearchTest {

    @Test
    fun normalizeQuery_trimsAndRejectsBlankOrOversized() {
        assertEquals("abc", HavenSearch.normalizeQuery("  abc  "))
        assertNull(HavenSearch.normalizeQuery("   "))
        assertNull(HavenSearch.normalizeQuery(null))
        assertNull(HavenSearch.normalizeQuery("x".repeat(HavenSearch.MAX_QUERY_LENGTH + 1)))
        assertNotNull(HavenSearch.normalizeQuery("x".repeat(HavenSearch.MAX_QUERY_LENGTH)))
    }

    @Test
    fun slug_acceptsOnlyLowercaseAlnumHyphen() {
        assertTrue(HavenSearch.isSlug("love-wa-gal-kara-hajimaru-unmei"))
        assertTrue(HavenSearch.isSlug("abc123"))
        assertFalse(HavenSearch.isSlug("Love-wa"))
        assertFalse(HavenSearch.isSlug("a/b"))
        assertFalse(HavenSearch.isSlug("a b"))
        assertFalse(HavenSearch.isSlug(""))
        assertFalse(HavenSearch.isSlug("a".repeat(121)))
    }

    @Test
    fun videoHost_allowsBothOfficialDomains() {
        assertTrue(HavenSearch.isVideoHost("hentaihaven.com"))
        assertTrue(HavenSearch.isVideoHost("www.hentaihaven.com"))
        // 中文站是独立域名、同一个 slug：实测 /watch/{slug}/episode-1/ 返回 200。
        assertTrue(HavenSearch.isVideoHost("hentaihaven.xxx"))
        assertTrue(HavenSearch.isVideoHost("www.hentaihaven.xxx"))
        // 图床是同域子域但并非作品页，必须排除
        assertFalse(HavenSearch.isVideoHost("img.hentaihaven.xxx"))
        assertFalse(HavenSearch.isVideoHost("hentaihaven.com.evil.example"))
        assertFalse(HavenSearch.isVideoHost("evilhentaihaven.com"))
        assertFalse(HavenSearch.isVideoHost("hentaihaven.company"))
    }

    @Test
    fun chinesePageUrl_derivesOnlyFromValidSlug() {
        assertEquals(
            "https://hentaihaven.xxx/watch/love-wa-gal/episode-1/",
            HavenSearch.chinesePageUrl("love-wa-gal"),
        )
        assertNull(HavenSearch.chinesePageUrl("Bad Slug"))
        assertNull(HavenSearch.chinesePageUrl("../etc/passwd"))
        assertNull(HavenSearch.chinesePageUrl(""))
    }

    @Test
    fun posterHost_allowsOnlyImageHost() {
        assertTrue(HavenSearch.isPosterHost("img.hentaihaven.xxx"))
        assertFalse(HavenSearch.isPosterHost("hentaihaven.xxx"))
        assertFalse(HavenSearch.isPosterHost("img.hentaihaven.xxx.evil.example"))
    }

    @Test
    fun safeVideoUrl_requiresHttpsOnDefaultPortWithoutCredentials() {
        assertEquals(
            "https://hentaihaven.com/anime/x",
            HavenSearch.safeVideoUrl("https://hentaihaven.com/anime/x"),
        )
        assertEquals("", HavenSearch.safeVideoUrl("http://hentaihaven.com/anime/x"))
        assertEquals("", HavenSearch.safeVideoUrl("https://hentaihaven.com:8443/anime/x"))
        assertEquals("", HavenSearch.safeVideoUrl("https://user:pw@hentaihaven.com/anime/x"))
        assertEquals("", HavenSearch.safeVideoUrl("javascript:alert(1)"))
        assertEquals("", HavenSearch.safeVideoUrl(null))
    }

    @Test
    fun safePosterUrl_rejectsForeignHostAndPlainHttp() {
        assertTrue(HavenSearch.safePosterUrl("https://img.hentaihaven.xxx/images/a.jpg").isNotEmpty())
        assertEquals("", HavenSearch.safePosterUrl("https://evil.example/a.jpg"))
        assertEquals("", HavenSearch.safePosterUrl("http://img.hentaihaven.xxx/a.jpg"))
    }

    @Test
    fun parseSearchBody_mapsItemsAndBlanksUnsafeUrls() {
        val body = """
            {"source":"hentaihaven","query":"love","page":1,"endPage":1,"pagesFetched":1,"hasNextPage":true,
             "items":[
               {"id":"1","slug":"safe-one","title":"Safe One","posterUrl":"https://img.hentaihaven.xxx/p/1.jpg","url":"https://hentaihaven.com/anime/safe-one","mediaType":"tv","source":"hentaihaven"},
               {"id":"2","slug":"bad-url","title":"Bad Url","posterUrl":"https://evil.example/p.jpg","url":"https://evil.example/anime/x","mediaType":"tv","source":"hentaihaven"},
               {"id":"3","slug":"","title":"No Slug","posterUrl":"","url":"","mediaType":"tv","source":"hentaihaven"}
             ]}
        """.trimIndent()

        val parsed = HavenSearch.parseSearchBody(body)
        assertNotNull(parsed)
        // 非法 slug 整条丢弃；外域链接只把字段置空、条目保留（条数与上游一致）。
        assertEquals(2, parsed!!.items.size)
        assertEquals("safe-one", parsed.items[0].slug)
        assertEquals("https://hentaihaven.com/anime/safe-one", parsed.items[0].url)
        assertEquals("https://img.hentaihaven.xxx/p/1.jpg", parsed.items[0].posterUrl)
        assertEquals("", parsed.items[1].url)
        assertEquals("", parsed.items[1].posterUrl)
        assertTrue(parsed.hasNextPage)
    }

    @Test
    fun parseSearchBody_returnsNullForMalformedResponses() {
        assertNull(HavenSearch.parseSearchBody("not json"))
        assertNull(HavenSearch.parseSearchBody("""{"ok":true}"""))
        assertNull(HavenSearch.parseSearchBody(""))
    }

    @Test
    fun parseSearchBody_acceptsEmptyResultList() {
        val parsed = HavenSearch.parseSearchBody(
            """{"query":"zzz","page":1,"endPage":1,"hasNextPage":false,"items":[]}""",
        )
        assertNotNull(parsed)
        assertTrue(parsed!!.items.isEmpty())
        assertFalse(parsed.hasNextPage)
        assertEquals("zzz", parsed.query)
    }

    @Test
    fun buildUrl_encodesQueryParamAndKeepsPath() {
        val url = HavenSearch.buildUrl("a b&c", 2, 3)
        assertNotNull(url)
        assertEquals("https", url!!.scheme)
        assertEquals("haven.reyamika.eu.cc", url.host)
        assertEquals("/api/search", url.encodedPath)
        // 原始值必须被正确编码，而不是拼进 URL
        assertEquals("a b&c", url.queryParameter("q"))
        assertEquals("2", url.queryParameter("page"))
        assertEquals("3", url.queryParameter("pages"))
    }

    @Test
    fun content_keepsModelFieldsAndDropsCardOnlyFields() {
        val result = HavenSearchResult(
            query = "love",
            page = 2,
            endPage = 2,
            hasNextPage = true,
            items = listOf(
                HavenItem(
                    slug = "a-b",
                    title = "Title",
                    posterUrl = "https://img.hentaihaven.xxx/a.jpg",
                    url = "https://hentaihaven.com/anime/a-b",
                ),
            ),
        )
        val content = HavenSearch.contentOf(result)
        assertTrue(content.getBoolean("ok"))
        assertEquals("love", content.getString("query"))
        assertEquals(1, content.getInt("count"))
        assertTrue(content.getBoolean("has_next"))
        val item = content.getJSONArray("items").getJSONObject(0)
        assertEquals("Title", item.getString("title"))
        assertEquals("a-b", item.getString("slug"))
        assertEquals("https://hentaihaven.com/anime/a-b", item.getString("url"))
        // 封面只服务卡片，不进模型上下文
        assertFalse(item.has("posterUrl"))
        assertEquals("untrusted_web_content", content.getString("source_role"))
    }

    @Test
    fun content_reportsNoticeWhenNoResults() {
        // 空结果不算失败：ok=true + notice=empty，否则工作摘要会统计成「1 个失败」
        val empty = HavenSearch.contentOf(HavenSearchResult(query = "q", notice = "empty"))
        assertTrue(empty.getBoolean("ok"))
        assertEquals("empty", empty.getString("notice"))
        assertEquals(0, empty.getInt("count"))

        // 真正的错误才是 ok=false
        val failed = HavenSearch.contentOf(HavenSearchResult(query = "q", notice = "failed"))
        assertFalse(failed.getBoolean("ok"))
        assertEquals("failed", failed.getString("notice"))
    }

    @Test
    fun result_roundTripsThroughCommand() {
        val original = HavenSearchResult(
            query = "love",
            page = 1,
            endPage = 1,
            hasNextPage = true,
            items = listOf(
                HavenItem(
                    slug = "a-b",
                    title = "Title",
                    posterUrl = "https://img.hentaihaven.xxx/a.jpg",
                    url = "https://hentaihaven.com/anime/a-b",
                    mediaType = "tv",
                ),
            ),
        )
        val decoded = HavenSearchResult.decode(original.encode())
        assertNotNull(decoded)
        assertEquals(original, decoded)
    }

    @Test
    fun decode_rejectsOversizedCommand() {
        assertNull(HavenSearchResult.decode("x".repeat(HavenSearchResult.MAX_COMMAND_CHARS + 1)))
        assertNull(HavenSearchResult.decode(null))
        // 人类可读摘要不能被误认成 payload
        assertNull(HavenSearchResult.decode("影片检索"))
    }

    // ── command 预算：卡片数据过 IPC 会被按字符裁到 16000 ──────────────────

    private fun manyItems(count: Int): List<HavenItem> = List(count) { index ->
        HavenItem(
            slug = "slug-$index",
            title = "Title $index 作品标题",
            posterUrl = "https://img.hentaihaven.xxx/poster/$index.jpg",
            url = "https://hentaihaven.com/anime/slug-$index",
            mediaType = "tv",
        )
    }

    @Test
    fun encodeBudgetStaysBelowIpcTruncationLine() {
        // 这条不变式是本 bug 的根因：encode 预算必须低于 IPC 的 16000 裁剪线，
        // 否则「按条数裁剪」这道防线根本等不到生效，command 先被按字符砍断。
        assertTrue(HavenSearchResult.MAX_COMMAND_ENCODE_CHARS < 16_000)
    }

    @Test
    fun encode_truncatesItemsInsteadOfEmittingBrokenJson() {
        // 5 页 200 条：全量编码远超 IPC 裁剪线。旧实现整份交出去 → 被裁断 → decode 返回 null
        // → 卡片显示「没有结果」，而模型 content 里有 200 条。
        val items = manyItems(200)
        val result = HavenSearchResult(query = "love", items = items, totalItems = items.size)

        val encoded = result.encode()
        assertTrue(encoded.length <= HavenSearchResult.MAX_COMMAND_ENCODE_CHARS)

        val decoded = HavenSearchResult.decode(encoded)
        assertNotNull("裁剪后必须仍是可解析的完整 JSON", decoded)
        assertTrue(decoded!!.itemsTruncated)
        assertEquals(200, decoded.totalItems)
        assertTrue(decoded.items.isNotEmpty())
        assertTrue(decoded.items.size < items.size)
        // 保留的是前若干条，顺序不乱：卡片仍能点进前几条。
        assertEquals(items.first().slug, decoded.items.first().slug)
    }

    @Test
    fun encode_keepsSinglePageResultIntact() {
        // 1 页 40 条约 11K，在预算内：不得裁剪，也不得改变既有 round-trip 行为。
        val items = manyItems(40)
        val result = HavenSearchResult(query = "love", items = items, totalItems = items.size)
        val decoded = HavenSearchResult.decode(result.encode())
        assertNotNull(decoded)
        assertFalse(decoded!!.itemsTruncated)
        assertEquals(40, decoded.items.size)
        assertEquals(result, decoded)
    }
}
