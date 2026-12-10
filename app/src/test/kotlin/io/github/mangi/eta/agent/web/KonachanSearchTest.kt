package io.github.mangi.eta.agent.web

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Konachan 图源的纯函数契约。
 *
 * 站点特性（2026-12-09 实测）决定了这里的每一条：
 *  - 必须用 `.net`（`.com` DNS 污染 + 代理 Cloudflare 403）；
 *  - 全年龄镜像：只有 `rating:s`，所以解析期也只收 safe；
 *  - 没有 `fav_count`，只有 `score`——不凭空造一个「0 人收藏」；
 *  - 图片 URL 必须落在 `konachan.net` 自己的主机上；
 *  - 帖子页只有 `/post/show/<id>` 可用（`/post/<id>` 是 404）。
 */
class KonachanSearchTest {

    private fun post(
        id: Long = 411366L,
        tags: String = "angel blue_eyes landscape original",
        author: String = "BattlequeenYume",
        rating: String = "s",
        sample: String = "https://konachan.net/sample/f7/e2/sample.jpg",
        file: String = "https://konachan.net/image/f7/e2/orig.jpg",
        score: Int = 22,
        width: Int = 2606,
        height: Int = 1704,
    ) = JSONObject()
        .put("id", id)
        .put("tags", tags)
        .put("author", author)
        .put("rating", rating)
        .put("sample_url", sample)
        .put("file_url", file)
        .put("score", score)
        .put("width", width)
        .put("height", height)

    private fun response(finalUrl: String, truncated: Boolean = false) = WebHttpResponse(
        requestedUrl = finalUrl,
        finalUrl = finalUrl,
        status = 200,
        contentType = "application/json",
        bytes = ByteArray(0),
        truncated = truncated,
    )

    // ── 标签与地址 ──────────────────────────────────────────────────────

    @Test
    fun tagsOf_appendsParentNoneUnlessVariantsRequested() {
        assertEquals("landscape parent:none", KonachanSearch.tagsOf("landscape", includeVariants = false))
        assertEquals("landscape", KonachanSearch.tagsOf("landscape", includeVariants = true))
    }

    @Test
    fun tagsOf_doesNotDuplicateCallerParentTag() {
        assertEquals("landscape parent:1234", KonachanSearch.tagsOf("landscape parent:1234", includeVariants = false))
    }

    @Test
    fun buildUrl_usesKonachanNetAndNativePage() {
        val url = KonachanSearch.buildUrl("landscape", limit = 24, page = 3, includeVariants = false)

        assertEquals("konachan.net", url.host)
        assertEquals("/post.json", url.encodedPath)
        assertEquals("landscape parent:none", url.queryParameter("tags"))
        assertEquals("24", url.queryParameter("limit"))
        // 页码是服务端原生的，不需要 offset 换算
        assertEquals("3", url.queryParameter("page"))
    }

    @Test
    fun buildUrl_clampsLimitAndPage() {
        val url = KonachanSearch.buildUrl("x", limit = 999, page = 0, includeVariants = true)

        assertEquals(KonachanSearch.MAX_POSTS.toString(), url.queryParameter("limit"))
        assertEquals("1", url.queryParameter("page"))
    }

    @Test
    fun postUrl_usesShowPath() {
        assertEquals("https://konachan.net/post/show/411366", KonachanSearch.postUrl(411366L))
    }

    // ── 解析 ────────────────────────────────────────────────────────────

    @Test
    fun parse_mapsFields() {
        val works = KonachanSearch.parseForTest(JSONArray().put(post()), limit = 24, searchTag = "landscape")

        val work = works.single()
        assertEquals("konachan:411366", work.id)
        assertEquals("BattlequeenYume", work.artist)
        assertEquals("https://konachan.net/sample/f7/e2/sample.jpg", work.thumbnail)
        assertEquals("https://konachan.net/image/f7/e2/orig.jpg", work.originalUrl)
        assertEquals("https://konachan.net/post/show/411366", work.sourceUrl)
        assertEquals(22, work.score)
        // 没有 fav_count 字段：保持 0，不凭空造数
        assertEquals(0, work.favCount)
        assertTrue(work.hasPopularity)
        assertEquals(2606, work.width)
        assertEquals(1704, work.height)
        assertEquals(ImageSearchSource.Konachan, work.sourceName)
        assertEquals("Konachan", ImageSearch.sourceLabel(work.id))
    }

    @Test
    fun parse_skipsNonSafeRating() {
        val array = JSONArray()
            .put(post(id = 1L, rating = "e"))
            .put(post(id = 2L, rating = "q"))
            .put(post(id = 3L, rating = "s"))

        val works = KonachanSearch.parseForTest(array, limit = 24, searchTag = "x")

        assertEquals(listOf("konachan:3"), works.map { it.id })
    }

    @Test
    fun parse_skipsForeignImageHosts() {
        val array = JSONArray()
            .put(post(id = 1L, sample = "https://evil.example/a.jpg"))
            .put(post(id = 2L, sample = "http://konachan.net/sample/a.jpg"))
            .put(post(id = 3L))

        val works = KonachanSearch.parseForTest(array, limit = 24, searchTag = "x")

        assertEquals(listOf("konachan:3"), works.map { it.id })
    }

    @Test
    fun parse_dropsOriginalUrlWhenHostIsForeign() {
        val works = KonachanSearch.parseForTest(
            JSONArray().put(post(file = "https://evil.example/orig.jpg")),
            limit = 24,
            searchTag = "x",
        )

        assertNull(works.single().originalUrl)
    }

    @Test
    fun parse_respectsLimitAndSkipsInvalidIds() {
        val array = JSONArray()
            .put(post(id = 0L))
            .put(post(id = 1L))
            .put(post(id = 2L))
            .put(post(id = 3L))

        val works = KonachanSearch.parseForTest(array, limit = 2, searchTag = "x")

        assertEquals(listOf("konachan:1", "konachan:2"), works.map { it.id })
    }

    // ── 标题 ────────────────────────────────────────────────────────────

    @Test
    fun titleFromTags_prefersSearchAnchor() {
        assertEquals(
            "landscape",
            KonachanSearch.titleFromTags("angel blue_eyes landscape original", 1L, "landscape"),
        )
    }

    @Test
    fun titleFromTags_fallsBackToCharacterTag() {
        assertEquals(
            "raiden shogun (genshin impact)",
            KonachanSearch.titleFromTags("highres raiden_shogun_(genshin_impact) 1girl", 1L, "zzz"),
        )
    }

    @Test
    fun titleFromTags_ignoresNoiseAndArtistTags() {
        assertEquals("Konachan #7", KonachanSearch.titleFromTags("highres wallpaper", 7L, "zzz"))
        assertEquals("Konachan #7", KonachanSearch.titleFromTags("artist:someone_(x)", 7L, "zzz"))
    }

    // ── 终态校验 ────────────────────────────────────────────────────────

    @Test
    fun isTrustworthy_onlyAcceptsKonachanNet() {
        assertTrue(KonachanSearch.isTrustworthy(response("https://konachan.net/post.json?tags=x")))
        assertFalse(KonachanSearch.isTrustworthy(response("https://konachan.com/post.json?tags=x")))
        assertFalse(KonachanSearch.isTrustworthy(response("http://konachan.net/post.json")))
        assertFalse(KonachanSearch.isTrustworthy(response("https://evil.example/post.json")))
        assertFalse(
            KonachanSearch.isTrustworthy(response("https://konachan.net/post.json", truncated = true)),
        )
    }
}
