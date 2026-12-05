package io.github.mangi.eta.agent.web

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 同一关键词连续搜索必须逐页往后翻，不能重端同一批。
 *
 * 用注入的假搜索器验证翻页决策本身（不触网）。
 */
class ImageSearchPagingTest {

    private fun work(id: String) = ImageSearchWork(
        id = id,
        title = "work-$id",
        artist = "artist",
        thumbnail = "https://i.pximg.net/thumb/$id.jpg",
        pages = 1,
    )

    private fun result(query: String, ids: List<String>) = ImageSearchResult(
        query = query,
        works = ids.map(::work),
    )

    private fun toolResult(r: ImageSearchResult) = AgentModelClient.ToolResult(
        content = JSONObject().put("ok", true).toString(),
        command = r.encode(),
    )

    private fun args(query: String, fresh: Boolean = false, pixivQuery: String? = null) = JSONObject().apply {
        put("query", query)
        put("source", "pixiv")
        pixivQuery?.let { put("pixiv_query", it) }
        put("max_results", 24)
        if (fresh) put("fresh", true)
    }

    @Test
    fun consecutiveSearchesAdvanceToNextPageAndSkipSeenIds() {
        val calls = mutableListOf<Int>()
        val fakeSearch: (String, Int) -> AgentModelClient.ToolResult = { tag, page ->
            calls += page
            toolResult(result(tag, (1..24).map { "p${page}-$it" }))
        }
        val first = ImageSearch.execute(
            args = args("paging-test-character", fresh = true, pixivQuery = "paging-test-character"),
            pixivEnabled = true,
            pixivSearch = fakeSearch,
            commonsSearch = { _, _ -> emptyList() },
            webSearch = null,
        )
        val firstWorks = ImageSearchResult.decode(first.command)?.works.orEmpty()
        assertEquals(24, firstWorks.size)
        assertEquals(listOf(1), calls)
        assertTrue(firstWorks.all { it.id.startsWith("p1-") })

        val second = ImageSearch.execute(
            args = args("paging-test-character", pixivQuery = "paging-test-character"),
            pixivEnabled = true,
            pixivSearch = fakeSearch,
            commonsSearch = { _, _ -> emptyList() },
            webSearch = null,
        )
        val secondWorks = ImageSearchResult.decode(second.command)?.works.orEmpty()
        assertEquals("第二次应当请求第 2 页", listOf(1, 2), calls)
        assertEquals(24, secondWorks.size)
        assertTrue("第二次结果必须是第 2 页的作品", secondWorks.all { it.id.startsWith("p2-") })
    }

    @Test
    fun explicitPixivTagWinsOverQueryVariants() {
        assertEquals("gordia", ImageSearch.pagingKeyOf("Gordia", "格尔黛 Gordia 鸣潮 Wuthering Waves"))
        assertEquals("gordia", ImageSearch.pagingKeyOf("gordia", "戈尔迪亚 鸣潮"))
    }

    @Test
    fun queryVariantKeepsSamePagingKeyWithoutExplicitTag() {
        // 真机案例：同一角色的三次搜索，用完整串做 key 会各自重置。
        val a = ImageSearch.pagingKeyOf(null, "格尔黛 Gordia 鸣潮 Wuthering Waves")
        val b = ImageSearch.pagingKeyOf(null, "格尔黛 Gordia 鸣潮")
        assertEquals("协和用修饰词差异不应该换组", a, b)
        assertEquals("格尔黛 gordia", a)
        // 换成日文名属于实质不同的检索，允许另起一组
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
            pixivEnabled = true,
            pixivSearch = fakeSearch,
            commonsSearch = { _, _ -> emptyList() },
            webSearch = null,
        )
        ImageSearch.execute(
            args = args("格尔黛 Gordia 鸣潮"),
            pixivEnabled = true,
            pixivSearch = fakeSearch,
            commonsSearch = { _, _ -> emptyList() },
            webSearch = null,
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
                pixivEnabled = true,
                pixivSearch = fakeSearch,
                commonsSearch = { _, _ -> emptyList() },
                webSearch = null,
            )
        }
        assertEquals("fresh=true 每次都从第 1 页开始", listOf(1, 1), calls)
    }
}
