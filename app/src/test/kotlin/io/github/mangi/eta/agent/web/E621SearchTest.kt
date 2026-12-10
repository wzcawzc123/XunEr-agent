package io.github.mangi.eta.agent.web

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * e621 图源的纯函数契约。
 *
 * 三个必须锁死的坑（都是实测踩到的）：
 *  1. **默认查询就会返回 explicit** → 默认强制 `rating:s`，解析期再按分级过滤一道；
 *  2. 缩略图在 `files.sample.jpg` / `.webp`，**不是** `files.sample.url`（那个字段是空的）；
 *     抽 100 条有 8 条没有 sample，必须回退 `files.preview.jpg`；
 *  3. `files.meta.ext` 会是 `mp4`（视频帖），必须按扩展名跳过。
 */
class E621SearchTest {

    private fun post(
        id: Long = 6912705L,
        rating: String = "s",
        ext: String = "png",
        sample: String? = "https://static1.e621.net/data/sample/0d/1f/x.jpg",
        preview: String? = "https://static1.e621.net/data/preview/0d/1f/x.jpg",
        original: String? = "https://static1.e621.net/data/0d/1f/x.png",
        width: Int = 2600,
        height: Int = 3500,
        score: Int = 20,
        fav: Int = 25,
        tags: List<String> = listOf("landscape", "scenic", "2025"),
    ) = JSONObject()
        .put("id", id)
        .put("rating", rating)
        .put("files", JSONObject()
            .put("meta", JSONObject().put("ext", ext))
            .put("original", JSONObject().put("width", width).put("height", height).put("url", original ?: ""))
            .put("sample", JSONObject().put("width", 850).put("height", 1144).put("jpg", sample ?: ""))
            .put("preview", JSONObject().put("width", 256).put("height", 345).put("jpg", preview ?: "")))
        .put("stats", JSONObject()
            .put("score", JSONObject().put("total", score).put("up", score + 2).put("down", -2))
            .put("fav_count", fav))
        .put("tags", JSONArray(tags))

    private fun response(finalUrl: String, truncated: Boolean = false) = WebHttpResponse(
        requestedUrl = finalUrl,
        finalUrl = finalUrl,
        status = 200,
        contentType = "application/json",
        bytes = ByteArray(0),
        truncated = truncated,
    )

    // ── 分级 ────────────────────────────────────────────────────────────

    @Test
    fun ratingParse_mapsToE621WireValues() {
        // e621 的 s 是 safe（Danbooru 的 s 是 sensitive），必须独立映射
        assertEquals(E621Search.Rating.Safe, E621Search.Rating.parse(null))
        assertEquals(E621Search.Rating.Safe, E621Search.Rating.parse("general"))
        assertEquals(E621Search.Rating.Safe, E621Search.Rating.parse("safe"))
        assertEquals(E621Search.Rating.Questionable, E621Search.Rating.parse("sensitive"))
        assertEquals(E621Search.Rating.Explicit, E621Search.Rating.parse("explicit"))
        assertEquals(E621Search.Rating.Explicit, E621Search.Rating.parse("r18"))
        assertEquals(E621Search.Rating.All, E621Search.Rating.parse("all"))
        // 未知值落到全年龄，不能默认放开
        assertEquals(E621Search.Rating.Safe, E621Search.Rating.parse("weird"))
    }

    // ── 标签与地址 ──────────────────────────────────────────────────────

    @Test
    fun tagsOf_appendsRatingAndParentNone() {
        assertEquals(
            "landscape rating:s parent:none",
            E621Search.tagsOf("landscape", E621Search.Rating.Safe, includeVariants = false),
        )
        assertEquals(
            "landscape rating:e",
            E621Search.tagsOf("landscape", E621Search.Rating.Explicit, includeVariants = true),
        )
        // All 不追加分级
        assertEquals("landscape", E621Search.tagsOf("landscape", E621Search.Rating.All, includeVariants = true))
    }

    @Test
    fun tagsOf_doesNotDuplicateCallerTags() {
        assertEquals(
            "landscape rating:q parent:123",
            E621Search.tagsOf("landscape rating:q parent:123", E621Search.Rating.Safe, includeVariants = false),
        )
    }

    @Test
    fun buildUrl_usesPostsJsonAndNativePage() {
        val url = E621Search.buildUrl("landscape", limit = 24, page = 3, E621Search.Rating.Safe, false)

        assertEquals("e621.net", url.host)
        assertEquals("/posts.json", url.encodedPath)
        assertEquals("landscape rating:s parent:none", url.queryParameter("tags"))
        assertEquals("24", url.queryParameter("limit"))
        assertEquals("3", url.queryParameter("page"))
    }

    @Test
    fun buildUrl_clampsLimitAndPage() {
        val url = E621Search.buildUrl("x", limit = 999, page = 0, E621Search.Rating.Safe, true)
        assertEquals(E621Search.MAX_POSTS.toString(), url.queryParameter("limit"))
        assertEquals("1", url.queryParameter("page"))
    }

    @Test
    fun postUrl_usesPostsPath() {
        assertEquals("https://e621.net/posts/6912705", E621Search.postUrl(6912705L))
    }

    // ── 解析 ────────────────────────────────────────────────────────────

    @Test
    fun parse_mapsFields() {
        val works = E621Search.parseForTest(JSONArray().put(post()), 24, "landscape")

        val work = works.single()
        assertEquals("e621:6912705", work.id)
        assertEquals("landscape", work.title)
        assertEquals("https://static1.e621.net/data/sample/0d/1f/x.jpg", work.thumbnail)
        assertEquals("https://static1.e621.net/data/0d/1f/x.png", work.originalUrl)
        assertEquals("https://e621.net/posts/6912705", work.sourceUrl)
        assertEquals(20, work.score)
        assertEquals(25, work.favCount)
        assertTrue(work.hasPopularity)
        assertEquals(2600, work.width)
        assertEquals(3500, work.height)
        assertEquals(ImageSearchSource.E621, work.sourceName)
        assertEquals("e621", ImageSearch.sourceLabel(work.id))
        // tags 是扁平 list，没有 artist: 前缀，作者无法可靠识别
        assertEquals("", work.artist)
    }

    @Test
    fun parse_skipsNonImageExtensions() {
        val array = JSONArray()
            .put(post(id = 1L, ext = "mp4"))
            .put(post(id = 2L, ext = "webm"))
            .put(post(id = 3L, ext = "jpg"))

        val works = E621Search.parseForTest(array, 24, "x")

        assertEquals(listOf("e621:3"), works.map { it.id })
    }

    @Test
    fun parse_fallsBackWhenSampleMissing() {
        // sample 缺失（实测 8%）→ 先回退 preview
        val viaPreview = E621Search.parseForTest(JSONArray().put(post(sample = null)), 24, "x").single()
        assertEquals("https://static1.e621.net/data/preview/0d/1f/x.jpg", viaPreview.thumbnail)

        // sample 与 preview 都缺 → 回退原图
        val viaOriginal = E621Search.parseForTest(
            JSONArray().put(post(sample = null, preview = null)),
            24,
            "x",
        ).single()
        assertEquals("https://static1.e621.net/data/0d/1f/x.png", viaOriginal.thumbnail)
    }

    @Test
    fun parse_skipsEntryWithoutAnyUsableImage() {
        val works = E621Search.parseForTest(
            JSONArray().put(post(sample = null, preview = null, original = null)),
            24,
            "x",
        )
        assertTrue(works.isEmpty())
    }

    @Test
    fun parse_filtersByRating() {
        val array = JSONArray()
            .put(post(id = 1L, rating = "s"))
            .put(post(id = 2L, rating = "q"))
            .put(post(id = 3L, rating = "e"))

        // 默认 Safe：只收 s
        assertEquals(listOf("e621:1"), E621Search.parseForTest(array, 24, "x").map { it.id })
        // 显式 Explicit：只收 e
        assertEquals(
            listOf("e621:3"),
            E621Search.parseForTest(array, 24, "x", E621Search.Rating.Explicit).map { it.id },
        )
        // All：不按分级过滤
        assertEquals(3, E621Search.parseForTest(array, 24, "x", E621Search.Rating.All).size)
    }

    @Test
    fun parse_skipsForeignImageHosts() {
        val array = JSONArray()
            .put(post(id = 1L, sample = "https://evil.example/x.jpg", preview = null, original = null))
            .put(post(id = 2L, sample = "http://static1.e621.net/x.jpg", preview = null, original = null))
            .put(post(id = 3L))

        assertEquals(listOf("e621:3"), E621Search.parseForTest(array, 24, "x").map { it.id })
    }

    @Test
    fun parse_respectsLimitAndSkipsInvalidIds() {
        val array = JSONArray()
            .put(post(id = 0L))
            .put(post(id = 1L))
            .put(post(id = 2L))
            .put(post(id = 3L))

        assertEquals(listOf("e621:1", "e621:2"), E621Search.parseForTest(array, 2, "x").map { it.id })
    }

    // ── 标题 ────────────────────────────────────────────────────────────

    @Test
    fun titleFromTags_prefersSearchAnchor() {
        assertEquals("scenic", E621Search.titleFromTags(listOf("2025", "scenic", "landscape"), 1L, "scenic"))
    }

    @Test
    fun titleFromTags_fallsBackToFirstMeaningfulTag() {
        assertEquals("scenic", E621Search.titleFromTags(listOf("2025", "1girl", "scenic"), 7L, "zzz"))
        // anthro / fur 是 e621 的高频泛标签，当标题没有信息量，按噪音处理
        assertEquals("e621 #7", E621Search.titleFromTags(listOf("anthro", "fur", "2025"), 7L, "zzz"))
    }

    @Test
    fun titleFromTags_fallsBackToIdWhenAllNoise() {
        assertEquals("e621 #7", E621Search.titleFromTags(listOf("1girl", "solo", "2025"), 7L, "zzz"))
        assertEquals("e621 #7", E621Search.titleFromTags(emptyList(), 7L, "zzz"))
    }

    // ── 终态校验 ────────────────────────────────────────────────────────

    @Test
    fun isTrustworthy_onlyAcceptsE621() {
        assertTrue(E621Search.isTrustworthy(response("https://e621.net/posts.json?tags=x")))
        assertFalse(E621Search.isTrustworthy(response("https://e926.net/posts.json?tags=x")))
        assertFalse(E621Search.isTrustworthy(response("http://e621.net/posts.json")))
        assertFalse(E621Search.isTrustworthy(response("https://evil.example/posts.json")))
        assertFalse(E621Search.isTrustworthy(response("https://e621.net/posts.json", truncated = true)))
    }
}
