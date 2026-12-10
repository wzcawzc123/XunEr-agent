package io.github.mangi.eta.agent.web

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 搜图翻页：同一关键词连续搜索必须逐页往后翻，不能重端同一批。
 *
 * 用注入的假搜索器验证决策本身（不触网）。覆盖 Pixiv 与 Commons 两个源。
 */
class ImageSearchPagingTest {

    private fun work(id: String) = ImageSearchWork(
        id = id,
        title = "work-$id",
        artist = "artist",
        thumbnail = "https://i.pximg.net/thumb/$id.jpg",
        pages = 1,
    )

    private fun commonsWork(id: String) = ImageSearchWork(
        id = id,
        title = "commons-$id",
        artist = "artist",
        thumbnail = "https://upload.wikimedia.org/thumb/$id.jpg",
        pages = 1,
        sourceUrl = "https://commons.wikimedia.org/wiki/File:$id.jpg",
    )

    private fun result(query: String, ids: List<String>) = ImageSearchResult(query = query, works = ids.map(::work))

    private fun toolResult(r: ImageSearchResult) = AgentModelClient.ToolResult(
        content = JSONObject().put("ok", true).toString(),
        command = r.encode(),
    )

    private fun args(query: String, fresh: Boolean = false, pixivQuery: String? = null, source: String = "pixiv") =
        JSONObject().apply {
            put("query", query)
            put("source", source)
            pixivQuery?.let { put("pixiv_query", it) }
            put("max_results", 24)
            if (fresh) put("fresh", true)
        }

    private val noPixiv: (String, Int) -> AgentModelClient.ToolResult = { _, _ -> toolResult(result("none", emptyList())) }
    private val noCommons: (String, Int, Int) -> List<ImageSearchWork> = { _, _, _ -> emptyList() }

    @Test
    fun consecutiveSearchesAdvanceToNextPageAndSkipSeenIds() {
        val calls = mutableListOf<Int>()
        val fakeSearch: (String, Int) -> AgentModelClient.ToolResult = { tag, page ->
            calls += page
            toolResult(result(tag, (1..24).map { "p${page}-$it" }))
        }
        val first = ImageSearch.execute(
            args = args("paging-test-character", fresh = true, pixivQuery = "paging-test-character"),
            pixivEnabled = true, pixivSearch = fakeSearch, commonsSearch = noCommons, webSearch = null,
        )
        val firstWorks = ImageSearchResult.decode(first.command)?.works.orEmpty()
        assertEquals(24, firstWorks.size)
        assertEquals(listOf(1), calls)

        val second = ImageSearch.execute(
            args = args("paging-test-character", pixivQuery = "paging-test-character"),
            pixivEnabled = true, pixivSearch = fakeSearch, commonsSearch = noCommons, webSearch = null,
        )
        val secondWorks = ImageSearchResult.decode(second.command)?.works.orEmpty()
        assertEquals("第二次应当请求第 2 页", listOf(1, 2), calls)
        assertTrue("第二次结果必须是第 2 页的作品", secondWorks.all { it.id.startsWith("p2-") })
    }

    @Test
    fun explicitPixivTagWinsOverQueryVariants() {
        assertEquals("gordia", ImageSearch.pagingKeyOf("Gordia", "格尔黛 Gordia 鸣潮 Wuthering Waves"))
        assertEquals("gordia", ImageSearch.pagingKeyOf("gordia", "戈尔迪亚 鸣潮"))
    }

    @Test
    fun queryVariantKeepsSamePagingKeyWithoutExplicitTag() {
        val a = ImageSearch.pagingKeyOf(null, "格尔黛 Gordia 鸣潮 Wuthering Waves")
        val b = ImageSearch.pagingKeyOf(null, "格尔黛 Gordia 鸣潮")
        assertEquals("修饰词差异不应该换组", a, b)
        assertEquals("格尔黛 gordia", a)
        val c = ImageSearch.pagingKeyOf(null, "格尔黛 ゴルディア 鳴潮")
        assertTrue(c != a)
    }

    @Test
    fun variantQueryContinuesPagingInSameGroup() {
        val calls = mutableListOf<Int>()
        val fakeSearch: (String, Int) -> AgentModelClient.ToolResult = { tag, page ->
            calls += page
            toolResult(result(tag, (1..24).map { "p${page}-$it" }))
        }
        ImageSearch.execute(
            args = args("格尔黛 Gordia 鸣潮 Wuthering Waves", fresh = true),
            pixivEnabled = true, pixivSearch = fakeSearch, commonsSearch = noCommons, webSearch = null,
        )
        ImageSearch.execute(
            args = args("格尔黛 Gordia 鸣潮"),
            pixivEnabled = true, pixivSearch = fakeSearch, commonsSearch = noCommons, webSearch = null,
        )
        assertEquals("补/删修饰词后应继续翻到第 2 页", listOf(1, 2), calls)
    }

    @Test
    fun freshResetsPagingGroup() {
        val calls = mutableListOf<Int>()
        val fakeSearch: (String, Int) -> AgentModelClient.ToolResult = { tag, page ->
            calls += page
            toolResult(result(tag, (1..24).map { "p${page}-$it" }))
        }
        repeat(2) {
            ImageSearch.execute(
                args = args("fresh-test-character", fresh = true, pixivQuery = "fresh-test-character"),
                pixivEnabled = true, pixivSearch = fakeSearch, commonsSearch = noCommons, webSearch = null,
            )
        }
        assertEquals("fresh=true 每次都从第 1 页开始", listOf(1, 1), calls)
    }

    @Test
    fun commonsPagingAdvancesOffsetAndSkipsSeenIds() {
        val offsets = mutableListOf<Int>()
        val fakeCommons: (String, Int, Int) -> List<ImageSearchWork> = { _, _, offset ->
            offsets += offset
            (1..24).map { commonsWork("c${offset}-$it") }
        }
        val first = ImageSearch.execute(
            args = args("commons-paging-test", fresh = true, source = "web"),
            pixivEnabled = true, pixivSearch = noPixiv, commonsSearch = fakeCommons, webSearch = null,
        )
        val firstWorks = ImageSearchResult.decode(first.command)?.works.orEmpty()
        assertEquals(24, firstWorks.size)
        assertEquals("首轮从 offset 0 开始", listOf(0), offsets)

        val second = ImageSearch.execute(
            args = args("commons-paging-test", source = "web"),
            pixivEnabled = true, pixivSearch = noPixiv, commonsSearch = fakeCommons, webSearch = null,
        )
        val secondWorks = ImageSearchResult.decode(second.command)?.works.orEmpty()
        // 每次请求 gsrlimit = remaining * 2 = 48，下一页 offset 应推进 48
        assertEquals(listOf(0, 48), offsets)
        assertTrue("第二轮必须是新作品", secondWorks.all { it.id.startsWith("c48-") })
    }

    @Test
    fun commonsQueryVariantContinuesSameGroup() {
        val offsets = mutableListOf<Int>()
        val fakeCommons: (String, Int, Int) -> List<ImageSearchWork> = { _, _, offset ->
            offsets += offset
            (1..24).map { commonsWork("d${offset}-$it") }
        }
        ImageSearch.execute(
            args = args("mountain sunrise", fresh = true, source = "web"),
            pixivEnabled = true, pixivSearch = noPixiv, commonsSearch = fakeCommons, webSearch = null,
        )
        ImageSearch.execute(
            args = args("mountain sunrise photo", source = "web"),
            pixivEnabled = true, pixivSearch = noPixiv, commonsSearch = fakeCommons, webSearch = null,
        )
        assertEquals(listOf(0, 48), offsets)
    }
}
