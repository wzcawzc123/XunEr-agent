package io.github.mangi.eta.agent.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * HavenSearch 多源聚合的纯函数契约。
 *
 * 不测 execute()：它需要真实 WebHttpTransport，项目没有该层的 mock 基础设施。
 * 网络之外的全部判定（白名单、解析、参数校验、content 契约）都在这里锁住。
 */
class HavenSearchTest {

    // ── 参数校验 ──────────────────────────────────────────────────────────

    @Test
    fun normalizeQuery_trimsAndRejectsBlankOrOversized() {
        assertEquals("abc", HavenSearch.normalizeQuery("  abc  "))
        assertNull(HavenSearch.normalizeQuery("   "))
        assertNull(HavenSearch.normalizeQuery(null))
        assertNull(HavenSearch.normalizeQuery("x".repeat(HavenSearch.MAX_QUERY_LENGTH + 1)))
        assertNotNull(HavenSearch.normalizeQuery("x".repeat(HavenSearch.MAX_QUERY_LENGTH)))
    }

    @Test
    fun normalizeSource_acceptsOnlyKnownValues() {
        assertEquals(HAVEN_SOURCE_AUTO, HavenSearch.normalizeSource(null))
        assertEquals(HAVEN_SOURCE_AUTO, HavenSearch.normalizeSource("  "))
        assertEquals(HAVEN_SOURCE_AUTO, HavenSearch.normalizeSource("AUTO"))
        assertEquals("adultembed", HavenSearch.normalizeSource("AdultEmbed"))
        assertEquals("perverzija", HavenSearch.normalizeSource("perverzija"))
        // 未知值必须拒绝，不能静默回落 auto——否则模型传错也看不出问题
        assertNull(HavenSearch.normalizeSource("hanime"))
        assertNull(HavenSearch.normalizeSource("pixiv"))
    }

    @Test
    fun isSlug_acceptsNumericIdOrHyphenSlug() {
        assertTrue(HavenSearch.isSlug("7232241"))
        assertTrue(HavenSearch.isSlug("love-wa-gal"))
        assertFalse(HavenSearch.isSlug("Bad Slug"))
        assertFalse(HavenSearch.isSlug("../etc/passwd"))
        assertFalse(HavenSearch.isSlug(""))
    }

    // ── AdultEmbed：播放页路径白名单 ──────────────────────────────────────

    @Test
    fun adultEmbedPlayerUrl_requiresExactPathShape() {
        assertEquals(
            "https://adultembed.com/player/embed/7232241/",
            AdultEmbedSource.safePlayerUrl("https://adultembed.com/player/embed/7232241/"),
        )
        // 不带尾斜杠也接受（服务端两种都通）
        assertTrue(AdultEmbedSource.safePlayerUrl("https://adultembed.com/player/embed/1").isNotEmpty())
        // 关键：同主机的其它路径必须拒绝，否则 API 投毒能让卡片跳到站内任意页
        assertEquals("", AdultEmbedSource.safePlayerUrl("https://adultembed.com/logout"))
        assertEquals("", AdultEmbedSource.safePlayerUrl("https://adultembed.com/settings"))
        assertEquals("", AdultEmbedSource.safePlayerUrl("https://adultembed.com/player/embed/abc/"))
        assertEquals("", AdultEmbedSource.safePlayerUrl("https://adultembed.com/player/embed/"))
        assertEquals("", AdultEmbedSource.safePlayerUrl("https://adultembed.com/player/embed/1/x/"))
        // 非本主机
        assertEquals("", AdultEmbedSource.safePlayerUrl("https://evil.example/player/embed/1/"))
        // 非 https / 带端口 / 带凭据
        assertEquals("", AdultEmbedSource.safePlayerUrl("http://adultembed.com/player/embed/1/"))
        assertEquals("", AdultEmbedSource.safePlayerUrl("https://adultembed.com:8443/player/embed/1/"))
        assertEquals("", AdultEmbedSource.safePlayerUrl(null))
    }

    @Test
    fun adultEmbed_playerUrlOfOnlyBuildsFromNumericId() {
        assertEquals("https://adultembed.com/player/embed/42/", AdultEmbedSource.playerUrlOf("42"))
        assertNull(AdultEmbedSource.playerUrlOf("abc"))
        assertNull(AdultEmbedSource.playerUrlOf(""))
        assertNull(AdultEmbedSource.playerUrlOf("1/../evil"))
    }

    @Test
    fun adultEmbed_parsesResultsAndMarksPlayable() {
        val body = """
            {"page":1,"per_page":2,"total":275757,"pages":137879,"next_page":2,
             "results":[
               {"id":7232241,"title":"Some Title","thumbnail":"https://adultembed.com/media/thumbnails/webp/pz-1.webp",
                "duration_seconds":1234.0,"performers":[{"name":"A"},{"name":"B"},{"name":"C"},{"name":"D"}],
                "studio":{"name":"Blacked"}},
               {"id":"not-a-number","title":"Bad","thumbnail":"https://evil.example/x.jpg","duration_seconds":0}
             ]}
        """.trimIndent()

        val parsed = AdultEmbedSource.parse(body)
        assertNotNull(parsed)
        // id 非纯数字整条丢弃（不能拼出播放地址）
        assertEquals(1, parsed!!.items.size)
        val item = parsed.items[0]
        assertEquals("Some Title", item.title)
        assertEquals("adultembed", item.sourceId)
        assertEquals(1234, item.durationSeconds)
        // performers 最多取 3 个，避免信息条被撑爆
        assertEquals(listOf("A", "B", "C"), item.performers)
        assertEquals("Blacked", item.studio)
        assertTrue(item.playable)
        assertTrue(parsed.hasNextPage)
    }

    @Test
    fun adultEmbed_rejectsForeignThumbnail() {
        val body = """{"page":1,"pages":1,"results":[{"id":1,"title":"T",
            "thumbnail":"https://evil.example/x.jpg","duration_seconds":10}]}"""
        val item = AdultEmbedSource.parse(body)!!.items.single()
        // 外域封面被置空，条目保留（条数与上游一致）
        assertEquals("", item.posterUrl)
    }

    @Test
    fun adultEmbed_returnsNullForMalformedBody() {
        assertNull(AdultEmbedSource.parse("not json"))
        assertNull(AdultEmbedSource.parse("""{"page":1}"""))
        assertNull(AdultEmbedSource.parse(""))
    }

    // ── Perverzija：页面白名单 ────────────────────────────────────────────

    @Test
    fun perverzijaPageUrl_allowsOnlyWatchAndPageHosts() {
        assertTrue(
            PerverzijaSource.safePageUrl("https://tube.perverzija.com/brazzersvip-x/").isNotEmpty(),
        )
        assertTrue(
            PerverzijaSource.safePageUrl("https://db.perverzija.com/scene/1-x").isNotEmpty(),
        )
        // 后台路径必须拒绝：API 投毒时不能把用户带进 wp-admin
        assertEquals("", PerverzijaSource.safePageUrl("https://tube.perverzija.com/wp-admin/"))
        assertEquals("", PerverzijaSource.safePageUrl("https://tube.perverzija.com/wp-login.php"))
        assertEquals("", PerverzijaSource.safePageUrl("https://tube.perverzija.com/wp-json/x"))
        assertEquals("", PerverzijaSource.safePageUrl("https://tube.perverzija.com/xmlrpc.php"))
        // 非白名单主机
        assertEquals("", PerverzijaSource.safePageUrl("https://evil.example/x"))
        assertEquals("", PerverzijaSource.safePageUrl("https://api.perverzija.com/v1/scenes"))
        // 协议与端口
        assertEquals("", PerverzijaSource.safePageUrl("http://tube.perverzija.com/x/"))
        assertEquals("", PerverzijaSource.safePageUrl(null))
    }

    @Test
    fun perverzija_parsesAndFallsBackToPageUrl() {
        val withWatch = """
            {"data":[{"id":98586,"title":"SisterTrick - X","duration":1569,
              "performers":[{"name":"Khloe Kapri"}],"studio":{"name":"SisterTrick"},
              "cover":"https://tube.perverzija.com/wp-content/uploads/a.jpg",
              "urls":{"watch":"https://tube.perverzija.com/sistertrick-x/",
                      "page":"https://db.perverzija.com/scene/98586-x"}}],
             "meta":{"page":1,"per_page":1,"pages":1179,"total":2357}}
        """.trimIndent()
        val parsed = PerverzijaSource.parse(withWatch)
        assertNotNull(parsed)
        val item = parsed!!.items.single()
        assertEquals("perverzija", item.sourceId)
        assertEquals("https://tube.perverzija.com/sistertrick-x/", item.url)
        assertEquals(1569, item.durationSeconds)
        // 这个源不保证能播放，必须标 false
        assertFalse(item.playable)
        assertTrue(parsed.hasNextPage)

        // 没有 watch 时退到 db 详情页
        val noWatch = """{"data":[{"id":1,"title":"T","urls":{"page":"https://db.perverzija.com/scene/1"}}],
            "meta":{"page":1,"pages":1}}"""
        assertEquals(
            "https://db.perverzija.com/scene/1",
            PerverzijaSource.parse(noWatch)!!.items.single().url,
        )
    }

    @Test
    fun perverzija_dropsUnsafeCoverAndNonNumericId() {
        val body = """{"data":[
            {"id":"abc","title":"Bad","urls":{"watch":"https://tube.perverzija.com/a/"}},
            {"id":2,"title":"Good","cover":"https://evil.example/x.jpg",
             "urls":{"watch":"https://evil.example/a/"}}
        ],"meta":{"page":1,"pages":1}}"""
        val parsed = PerverzijaSource.parse(body)!!
        // 非数字 id 整条丢弃
        assertEquals(1, parsed.items.size)
        assertEquals("", parsed.items[0].posterUrl)
        // 外域 watch 被置空，条目保留
        assertEquals("", parsed.items[0].url)
    }

    // ── HentaiHaven（保留源，不进 auto） ──────────────────────────────────

    @Test
    fun haven_parsesAndTrimsToPerPage() {
        val body = """{"query":"x","page":1,"endPage":1,"hasNextPage":true,"items":[
            {"slug":"a-b","title":"T1","posterUrl":"https://img.hentaihaven.xxx/a.jpg",
             "url":"https://hentaihaven.com/video/a-b/episode-1/","mediaType":"tv"},
            {"slug":"c-d","title":"T2","posterUrl":"https://img.hentaihaven.xxx/c.jpg",
             "url":"https://hentaihaven.xxx/watch/c-d/episode-1/","mediaType":"tv"},
            {"slug":"Bad Slug","title":"T3"}
        ]}"""
        val parsed = HentaiHavenSource.parse(body, perPage = 1)
        assertNotNull(parsed)
        // 非法 slug 丢弃；perPage=1 只留一条
        assertEquals(1, parsed!!.items.size)
        assertEquals("haven", parsed.items[0].sourceId)
        assertTrue(parsed.items[0].playable)
        assertTrue(parsed.hasNextPage)
    }

    @Test
    fun haven_dropsLinksBecauseDomainsAreHijacked() {
        val body = """{"items":[{"slug":"x","title":"T",
            "posterUrl":"https://img.hentaihaven.xxx/a.jpg",
            "url":"https://hentaihaven.xxx/watch/x/episode-1/"}]}"""
        val item = HentaiHavenSource.parse(body, 10)!!.items.single()
        // 2026-12-09 实测：.xxx / .com 的 DNS 已落到 Meta 地址段，域名易主。
        // 源保留，但不再产出任何指向这两个域的链接或封面。
        assertEquals("", item.url)
        assertEquals("", item.posterUrl)
    }

    @Test
    fun haven_chinesePageUrlIsDisabledWhileSiteIsDead() {
        assertFalse(HentaiHavenSource.SITE_ALIVE)
        assertNull(HavenSearch.chinesePageUrl("x"))
    }

    @Test
    fun haven_returnsNullForMalformedBody() {
        assertNull(HentaiHavenSource.parse("not json", 10))
        assertNull(HentaiHavenSource.parse("""{"ok":true}""", 10))
    }

    // ── AdultEmbed：请求参数名 ────────────────────────────────────────────

    @Test
    fun adultEmbed_usesQueryParamNotQ() {
        val url = AdultEmbedSource.buildUrl("sister", 1, 24)!!
        // 实测：传 q= 会被服务端静默忽略，返回默认最新列表（与关键词无关）。
        // 这个断言是防止有人「顺手」把参数改回 q。
        assertEquals("sister", url.queryParameter("query"))
        assertNull(url.queryParameter("q"))
        assertEquals("24", url.queryParameter("per_page"))
        assertEquals("1", url.queryParameter("page"))
    }

    @Test
    fun adultEmbed_clampsPerPageToServerMaximum() {
        // 服务端实测支持到 100，超过本地先夹紧，不让模型传出无意义的超大值
        val url = AdultEmbedSource.buildUrl("x", 1, 999)!!
        assertEquals("100", url.queryParameter("per_page"))
        val low = AdultEmbedSource.buildUrl("x", 1, 0)!!
        assertEquals("1", low.queryParameter("per_page"))
    }

    @Test
    fun adultEmbed_prefersApiEmbedUrlAndFallsBackToId() {
        // API 给 embed.url 时优先用它（实测 pornalizer.app 与 adultembed.com 同页）
        val withEmbed = """{"page":1,"pages":1,"results":[{"id":42,"title":"T",
            "embed":{"url":"https://pornalizer.app/player/embed/42/"}}]}"""
        assertEquals(
            "https://pornalizer.app/player/embed/42/",
            AdultEmbedSource.parse(withEmbed)!!.items.single().url,
        )
        // 没有 embed 时用 id 拼，不能留空导致卡片点不动
        val noEmbed = """{"page":1,"pages":1,"results":[{"id":42,"title":"T"}]}"""
        assertEquals(
            "https://adultembed.com/player/embed/42/",
            AdultEmbedSource.parse(noEmbed)!!.items.single().url,
        )
        // embed.url 指向站内非播放路径时必须拒绝，退回 id 拼装
        val badEmbed = """{"page":1,"pages":1,"results":[{"id":42,"title":"T",
            "embed":{"url":"https://adultembed.com/logout"}}]}"""
        assertEquals(
            "https://adultembed.com/player/embed/42/",
            AdultEmbedSource.parse(badEmbed)!!.items.single().url,
        )
    }

    @Test
    fun adultEmbed_fallsBackToPosterWhenThumbnailMissing() {
        val body = """{"page":1,"pages":1,"results":[{"id":1,"title":"T",
            "thumbnail":null,"poster":"https://adultembed.com/p/big.jpg"}]}"""
        assertEquals(
            "https://adultembed.com/p/big.jpg",
            AdultEmbedSource.parse(body)!!.items.single().posterUrl,
        )
    }

    @Test
    fun adultEmbed_readsViewAndLikeStats() {
        val body = """{"page":1,"pages":1,"results":[{"id":1,"title":"T",
            "stats":{"views":123,"likes":7}}]}"""
        val item = AdultEmbedSource.parse(body)!!.items.single()
        assertEquals(123, item.viewCount)
        assertEquals(7, item.likeCount)
    }

    // ── 工具名兼容 ────────────────────────────────────────────────────────

    @Test
    fun isTool_acceptsLegacyNameSoOldCardsStillRender() {
        // 5.17/5.18 的会话记录里存的是 haven_search；改名后必须继续认它，
        // 否则升级后旧卡片会退化成普通工具行（封面全丢）。
        assertTrue(HavenSearch.isTool("video_search"))
        assertTrue(HavenSearch.isTool("haven_search"))
        assertFalse(HavenSearch.isTool("image_search"))
        assertFalse(HavenSearch.isTool("web_search"))
    }

    @Test
    fun sourceIds_matchRegisteredSources() {
        // 错误提示与 schema 共用这个列表，防止加源时漏改一处
        val ids = HavenSearch.sourceIds()
        assertEquals("auto", ids.first())
        assertTrue(ids.containsAll(listOf("adultembed", "perverzija", "haven")))
        assertEquals(ids.size, ids.toSet().size)
    }

    // ── 共用白名单 ────────────────────────────────────────────────────────

    @Test
    fun posterHost_allowsTwoImageHostsOnly() {
        assertTrue(HavenSearch.isPosterHost("adultembed.com"))
        assertTrue(HavenSearch.isPosterHost("tube.perverzija.com"))
        // haven 图床已随主站易主，不再放行
        assertFalse(HavenSearch.isPosterHost("img.hentaihaven.xxx"))
        assertFalse(HavenSearch.isPosterHost("evil.example"))
        assertFalse(HavenSearch.isPosterHost("adultembed.com.evil.example"))
        assertFalse(HavenSearch.isPosterHost("api.perverzija.com"))
    }

    @Test
    fun videoHost_rejectsHijackedHavenDomains() {
        assertTrue(HavenSearch.isVideoHost("adultembed.com"))
        assertTrue(HavenSearch.isVideoHost("tube.perverzija.com"))
        assertTrue(HavenSearch.isVideoHost("db.perverzija.com"))
        // 整域（含子域通配）都不再放行：域名已易主
        assertFalse(HavenSearch.isVideoHost("hentaihaven.com"))
        assertFalse(HavenSearch.isVideoHost("hentaihaven.xxx"))
        assertFalse(HavenSearch.isVideoHost("www.hentaihaven.com"))
        assertFalse(HavenSearch.isVideoHost("img.hentaihaven.xxx"))
    }

    @Test
    fun openableUrl_acceptsEachSourcesOwnWhitelist() {
        // AdultEmbed 播放页（含 pornalizer 镜像）
        assertTrue(HavenSearch.isOpenableUrl("https://adultembed.com/player/embed/12345/"))
        assertTrue(HavenSearch.isOpenableUrl("https://pornalizer.app/player/embed/12345/"))
        // Perverzija：作品站是根下单段 slug，资料站是 /scene/<id>-<slug>（实测形态）
        assertTrue(HavenSearch.isOpenableUrl("https://tube.perverzija.com/hentaied-talia-mint-real-life-hentai/"))
        assertTrue(HavenSearch.isOpenableUrl("https://db.perverzija.com/scene/296472-hentaied-talia-mint"))
        // Eporner 播放页
        assertTrue(HavenSearch.isOpenableUrl("https://www.eporner.com/embed/r0AzcOLp7TO/"))
    }

    @Test
    fun openableUrl_stripsQueryAndFragment() {
        // 路径已锁死，参数只会带来站内开放跳转与追踪参数
        assertEquals(
            "https://adultembed.com/player/embed/12345/",
            AdultEmbedSource.safePlayerUrl("https://adultembed.com/player/embed/12345/?redirect=https://evil.example#x"),
        )
        assertEquals(
            "https://www.eporner.com/embed/r0AzcOLp7TO/",
            EpornerSource.safePlayerUrl("https://www.eporner.com/embed/r0AzcOLp7TO/?utm=1#top"),
        )
        assertEquals(
            "https://tube.perverzija.com/hentaied-talia-mint/",
            PerverzijaSource.safePageUrl("https://tube.perverzija.com/hentaied-talia-mint/?ref=x#y"),
        )
    }

    @Test
    fun perverzijaPageUrl_rejectsEncodedBypassAndNestedPaths() {
        // 编码变体不能绕过：服务端同样会解码，所以先解码再判
        assertEquals("", PerverzijaSource.safePageUrl("https://tube.perverzija.com/wp%2dadmin/"))
        assertEquals("", PerverzijaSource.safePageUrl("https://tube.perverzija.com/%2e%2e/logout"))
        // 单段 slug 之外的多段路径一律拒绝
        assertEquals("", PerverzijaSource.safePageUrl("https://tube.perverzija.com/a/b/"))
        assertEquals("", PerverzijaSource.safePageUrl("https://tube.perverzija.com/logout"))
        assertEquals("", PerverzijaSource.safePageUrl("https://tube.perverzija.com/account"))
        // 资料站必须是 /scene/<数字>-<slug>
        assertEquals("", PerverzijaSource.safePageUrl("https://db.perverzija.com/scene/some-slug"))
        assertEquals("", PerverzijaSource.safePageUrl("https://db.perverzija.com/other/1-x"))
    }

    @Test
    fun openableUrl_rejectsOldCardsAndForeignHosts() {
        // 旧会话里存下的 haven 链接：渲染期必须拦下，否则会把用户带到已易主的域名
        assertFalse(HavenSearch.isOpenableUrl("https://hentaihaven.xxx/watch/x/episode-1/"))
        assertFalse(HavenSearch.isOpenableUrl("https://hentaihaven.com/video/a-b/episode-1/"))
        // 路径不在白名单内（同主机其它路径）
        assertFalse(HavenSearch.isOpenableUrl("https://adultembed.com/logout"))
        assertFalse(HavenSearch.isOpenableUrl("https://tube.perverzija.com/wp-admin/"))
        // 异域、明文、空值
        assertFalse(HavenSearch.isOpenableUrl("https://evil.example/player/embed/1/"))
        assertFalse(HavenSearch.isOpenableUrl("http://adultembed.com/player/embed/1/"))
        assertFalse(HavenSearch.isOpenableUrl(""))
        assertFalse(HavenSearch.isOpenableUrl(null))
    }

    @Test
    fun posterUrls_areWhitelistedByHost() {
        assertEquals(
            "https://adultembed.com/media/thumbnails/webp/pz-1.webp",
            HavenSearch.safePosterUrl("https://adultembed.com/media/thumbnails/webp/pz-1.webp"),
        )
        assertEquals("", HavenSearch.safePosterUrl("https://evil.example/x.jpg"))
        assertEquals("", HavenSearch.safePosterUrl("http://adultembed.com/x.jpg"))
        // api 主机不是图片源
        assertEquals("", HavenSearch.safePosterUrl("https://api.perverzija.com/x.jpg"))
        assertEquals(
            "https://tube.perverzija.com/a.jpg",
            HavenSearch.safePerverzijaCover("https://tube.perverzija.com/a.jpg"),
        )
        assertEquals("", HavenSearch.safePerverzijaCover("https://adultembed.com/a.jpg"))
    }

    // ── content 契约 ──────────────────────────────────────────────────────

    @Test
    fun content_keepsModelFieldsAndDropsCardOnlyFields() {
        val result = HavenSearchResult(
            query = "sister",
            source = "adultembed",
            page = 2,
            hasNextPage = true,
            adultembedStatus = "ok",
            items = listOf(
                HavenItem(
                    slug = "42",
                    title = "Title",
                    posterUrl = "https://adultembed.com/x.webp",
                    url = "https://adultembed.com/player/embed/42/",
                    sourceId = "adultembed",
                    sourceName = "AdultEmbed",
                    durationSeconds = 1569,
                    performers = listOf("Someone"),
                    playable = true,
                ),
            ),
        )
        val content = HavenSearch.contentOf(result)
        assertTrue(content.getBoolean("ok"))
        assertEquals(1, content.getInt("count"))
        val item = content.getJSONArray("items").getJSONObject(0)
        assertEquals("Title", item.getString("title"))
        assertEquals("adultembed", item.getString("source"))
        assertTrue(item.getBoolean("playable"))
        // 卡片专用字段不进模型上下文
        assertFalse(item.has("posterUrl"))
        assertFalse(item.has("durationSeconds"))
        assertFalse(item.has("performers"))
    }

    @Test
    fun content_emptyResultIsNotFailure() {
        // 空结果回 ok=true + notice=empty，否则会被统计成「1 个失败」（旧版踩过）
        val empty = HavenSearch.contentOf(HavenSearchResult(query = "q", notice = "empty"))
        assertTrue(empty.getBoolean("ok"))
        assertEquals("empty", empty.getString("notice"))

        // 真正的失败才是 ok=false
        val failed = HavenSearch.contentOf(HavenSearchResult(query = "q", notice = "failed"))
        assertFalse(failed.getBoolean("ok"))
    }

    @Test
    fun result_roundTripsThroughCommand() {
        val original = HavenSearchResult(
            query = "q",
            source = "auto",
            page = 1,
            hasNextPage = true,
            adultembedStatus = "ok",
            perverzijaStatus = "empty",
            items = listOf(
                HavenItem(
                    slug = "1",
                    title = "T",
                    posterUrl = "https://adultembed.com/a.webp",
                    url = "https://adultembed.com/player/embed/1/",
                    sourceId = "adultembed",
                    sourceName = "AdultEmbed",
                    durationSeconds = 10,
                    performers = listOf("P"),
                    studio = "S",
                    playable = true,
                ),
            ),
        )
        assertEquals(original, HavenSearchResult.decode(original.encode()))
    }

    @Test
    fun decode_rejectsOversizedOrForeignCommand() {
        assertNull(HavenSearchResult.decode("x".repeat(HavenSearchResult.MAX_COMMAND_CHARS + 1)))
        assertNull(HavenSearchResult.decode(null))
        assertNull(HavenSearchResult.decode("影片检索"))
    }
}
