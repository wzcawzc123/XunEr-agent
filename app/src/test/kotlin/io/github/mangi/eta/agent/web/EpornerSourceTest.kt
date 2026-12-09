package io.github.mangi.eta.agent.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Eporner 源的纯函数契约。
 *
 * 三个必须锁死的坑（都是实测踩到的）：
 *  1. **空 query 会返回全库**（total_count 100000）——必须硬拒，不是「没结果」；
 *  2. 播放页只接受 `/embed/{字母数字}/`，同主机其它路径一律拒绝；
 *  3. 抽样约 40~48% 的结果同时带真人关键词，必须按 keywords 过滤并如实计数。
 */
class EpornerSourceTest {

    private fun video(
        id: String = "r0AzcOLp7TO",
        title: String = "Otonari No Nie Episode 2",
        keywords: String = "hentai, cartoon, animated",
        embed: String = "https://www.eporner.com/embed/r0AzcOLp7TO/",
        thumb: String = "https://static-ca-cdn.eporner.com/thumbs/1/19/1.jpg",
        views: Int = 1234,
        lengthSec: Int = 600,
    ) = org.json.JSONObject()
        .put("id", id)
        .put("title", title)
        .put("keywords", keywords)
        .put("embed", embed)
        .put("default_thumb", org.json.JSONObject().put("src", thumb))
        .put("views", views)
        .put("length_sec", lengthSec)

    private fun body(vararg videos: org.json.JSONObject, page: Int = 1, totalPages: Int = 5): String =
        org.json.JSONObject()
            .put("page", page)
            .put("total_pages", totalPages)
            .put("videos", org.json.JSONArray().apply { videos.forEach { put(it) } })
            .toString()

    // ── 地址 ────────────────────────────────────────────────────────────

    @Test
    fun buildUrl_rejectsBlankQuery() {
        // 空词会拿到全库最新列表，那不是搜索结果
        assertNull(EpornerSource.buildUrl("", page = 1, perPage = 24))
        assertNull(EpornerSource.buildUrl("   ", page = 1, perPage = 24))
    }

    @Test
    fun buildUrl_usesQueryParameterAndJsonFormat() {
        val url = EpornerSource.buildUrl("sister", page = 2, perPage = 24)!!

        assertEquals("www.eporner.com", url.host)
        assertEquals("/api/v2/video/search/", url.encodedPath)
        assertEquals("sister", url.queryParameter("query"))
        assertEquals("json", url.queryParameter("format"))
        assertEquals("24", url.queryParameter("per_page"))
        assertEquals("2", url.queryParameter("page"))
    }

    @Test
    fun buildUrl_clampsPageAndPerPage() {
        // page=0 服务端会静默当第 1 页；per_page 超上限无意义
        val url = EpornerSource.buildUrl("x", page = 0, perPage = 999)!!
        assertEquals("1", url.queryParameter("page"))
        assertEquals(EpornerSource.MAX_PER_PAGE.toString(), url.queryParameter("per_page"))
    }

    // ── 白名单 ──────────────────────────────────────────────────────────

    @Test
    fun safePlayerUrl_acceptsEmbedPathOnly() {
        assertEquals(
            "https://www.eporner.com/embed/r0AzcOLp7TO/",
            EpornerSource.safePlayerUrl("https://www.eporner.com/embed/r0AzcOLp7TO/"),
        )
        // 同主机其它路径一律拒绝
        assertEquals("", EpornerSource.safePlayerUrl("https://www.eporner.com/logout"))
        assertEquals("", EpornerSource.safePlayerUrl("https://www.eporner.com/video-r0AzcOLp7TO/x/"))
        // id 形态不符
        assertEquals("", EpornerSource.safePlayerUrl("https://www.eporner.com/embed/../logout"))
        assertEquals("", EpornerSource.safePlayerUrl("https://www.eporner.com/embed/"))
        // 异域与明文
        assertEquals("", EpornerSource.safePlayerUrl("https://evil.example/embed/r0AzcOLp7TO/"))
        assertEquals("", EpornerSource.safePlayerUrl("http://www.eporner.com/embed/r0AzcOLp7TO/"))
        assertEquals("", EpornerSource.safePlayerUrl(null))
    }

    @Test
    fun safeThumbUrl_onlyAcceptsOwnCdn() {
        assertEquals(
            "https://static-ca-cdn.eporner.com/thumbs/1/19/1.jpg",
            EpornerSource.safeThumbUrl("https://static-ca-cdn.eporner.com/thumbs/1/19/1.jpg"),
        )
        assertEquals("", EpornerSource.safeThumbUrl("https://evil.example/1.jpg"))
        assertEquals("", EpornerSource.safeThumbUrl("https://www.eporner.com/1.jpg"))
        assertEquals("", EpornerSource.safeThumbUrl(null))
    }

    @Test
    fun isTrustworthy_onlyAcceptsApiHost() {
        fun response(finalUrl: String, truncated: Boolean = false) = WebHttpResponse(
            requestedUrl = finalUrl,
            finalUrl = finalUrl,
            status = 200,
            contentType = "application/json",
            bytes = ByteArray(0),
            truncated = truncated,
        )

        assertTrue(EpornerSource.isTrustworthy(response("https://www.eporner.com/api/v2/video/search/")))
        assertFalse(EpornerSource.isTrustworthy(response("https://eporner.com/api/v2/video/search/")))
        assertFalse(EpornerSource.isTrustworthy(response("http://www.eporner.com/api/v2/video/search/")))
        assertFalse(EpornerSource.isTrustworthy(response("https://evil.example/x")))
        assertFalse(
            EpornerSource.isTrustworthy(response("https://www.eporner.com/api/v2/video/search/", truncated = true)),
        )
    }

    // ── 真人内容过滤 ────────────────────────────────────────────────────

    @Test
    fun isLiveAction_matchesWholeWordsOnly() {
        assertTrue(EpornerSource.isLiveAction("amateur, homemade, hentai"))
        assertTrue(EpornerSource.isLiveAction("cosplay"))
        assertTrue(EpornerSource.isLiveAction("hentai, pov, big dick"))
        assertFalse(EpornerSource.isLiveAction("cartoon, animated, hentai"))
        // 整词匹配：povray 不该被 pov 命中
        assertFalse(EpornerSource.isLiveAction("povray, hentai"))
        assertFalse(EpornerSource.isLiveAction(""))
    }

    // ── 解析 ────────────────────────────────────────────────────────────

    @Test
    fun parse_mapsFields() {
        val result = EpornerSource.parse(body(video()), perPage = 24)!!

        val item = result.items.single()
        assertEquals("r0AzcOLp7TO", item.slug)
        assertEquals("Otonari No Nie Episode 2", item.title)
        assertEquals("https://www.eporner.com/embed/r0AzcOLp7TO/", item.url)
        assertEquals("https://static-ca-cdn.eporner.com/thumbs/1/19/1.jpg", item.posterUrl)
        assertEquals("eporner", item.sourceId)
        assertEquals("Eporner", item.sourceName)
        assertTrue(item.playable)
        assertEquals(600, item.durationSeconds)
        assertEquals(1234, item.viewCount)
        // rate 是评分不是点赞数
        assertEquals(0, item.likeCount)
        assertEquals(HavenStatus.OK, result.status)
        assertTrue(result.hasNextPage)
        assertEquals(0, result.droppedCount)
    }

    @Test
    fun parse_dropsLiveActionAndCountsThem() {
        val result = EpornerSource.parse(
            body(
                video(id = "aaaaaaaaaaa", keywords = "amateur, homemade, hentai"),
                video(id = "bbbbbbbbbbb", keywords = "cartoon, animated"),
                video(id = "ccccccccccc", keywords = "cosplay, hentai"),
            ),
            perPage = 24,
        )!!

        assertEquals(listOf("bbbbbbbbbbb"), result.items.map { it.slug })
        assertEquals(2, result.droppedCount)
    }

    @Test
    fun parse_skipsItemsWithoutUsableEmbed() {
        val result = EpornerSource.parse(
            body(
                video(id = "aaaaaaaaaaa", embed = "https://www.eporner.com/logout"),
                video(id = "bbbbbbbbbbb"),
            ),
            perPage = 24,
        )!!

        assertEquals(listOf("bbbbbbbbbbb"), result.items.map { it.slug })
    }

    @Test
    fun parse_skipsMalformedIds() {
        val result = EpornerSource.parse(
            body(video(id = "bad id!"), video(id = "short", embed = "https://www.eporner.com/embed/short/")),
            perPage = 24,
        )!!

        assertTrue(result.items.isEmpty())
    }

    @Test
    fun parse_reportsEmptyWhenEverythingWasFiltered() {
        val result = EpornerSource.parse(body(video(keywords = "amateur")), perPage = 24)!!

        assertEquals(HavenStatus.EMPTY, result.status)
        assertEquals(1, result.droppedCount)
    }

    @Test
    fun parse_respectsPerPage() {
        val result = EpornerSource.parse(
            body(video(id = "aaaaaaaaaaa"), video(id = "bbbbbbbbbbb"), video(id = "ccccccccccc")),
            perPage = 2,
        )!!

        assertEquals(2, result.items.size)
    }

    @Test
    fun parse_hasNextPageFollowsTotalPages() {
        assertTrue(EpornerSource.parse(body(video(), page = 1, totalPages = 5), 24)!!.hasNextPage)
        assertFalse(EpornerSource.parse(body(video(), page = 5, totalPages = 5), 24)!!.hasNextPage)
        // 越界页服务端返回 200 + 空数组，归 empty 而不是 unavailable
        val outOfRange = EpornerSource.parse(body(page = 999, totalPages = 5), 24)!!
        assertEquals(HavenStatus.EMPTY, outOfRange.status)
        assertTrue(outOfRange.items.isEmpty())
    }

    @Test
    fun parse_returnsNullForMalformedBody() {
        assertNull(EpornerSource.parse("not json", 24))
        assertNull(EpornerSource.parse("""{"ok":true}""", 24))
    }

    // ── 接线 ────────────────────────────────────────────────────────────

    @Test
    fun sourceIsRegisteredAndExplicitOnly() {
        assertTrue(HavenSearch.sources.any { it.id == EpornerSource.id })
        assertTrue(HavenSearch.sourceIds().contains(EpornerSource.id))
        assertEquals("eporner", HavenSearch.normalizeSource("eporner"))
        assertNull(HavenSearch.normalizeSource("epornerr"))
    }

    @Test
    fun openableUrl_acceptsEpornerEmbedAndRejectsTheRest() {
        assertTrue(HavenSearch.isOpenableUrl("https://www.eporner.com/embed/r0AzcOLp7TO/"))
        assertFalse(HavenSearch.isOpenableUrl("https://www.eporner.com/video-r0AzcOLp7TO/x/"))
        assertFalse(HavenSearch.isOpenableUrl("https://evil.example/embed/r0AzcOLp7TO/"))
    }

    @Test
    fun contentReportsEpornerStatusAndFilteredCount() {
        val content = HavenSearch.contentOf(
            HavenSearchResult(
                query = "sister",
                source = EpornerSource.id,
                items = listOf(
                    HavenItem(slug = "x", title = "t", url = "https://www.eporner.com/embed/x/", sourceId = "eporner"),
                ),
                epornerStatus = HavenStatus.OK,
                filteredOut = 12,
            ),
        )

        assertEquals("ok", content.getString("eporner_status"))
        assertEquals(12, content.getInt("filtered_out"))
    }

    @Test
    fun contentOmitsFilteredCountWhenNothingWasFiltered() {
        val content = HavenSearch.contentOf(HavenSearchResult(query = "x", source = "adultembed"))

        assertFalse(content.has("filtered_out"))
        assertNotNull(content.get("eporner_status"))
    }
}
