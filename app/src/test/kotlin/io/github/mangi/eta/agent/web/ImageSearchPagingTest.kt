package io.github.mangi.eta.agent.web

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 同一关键词连续搜索必须逐页往后翻，不能重端同一批。
 *
 * 用注入的假搜索器验证翻页决策本身（不触网）：第一次给 p1，第二次应当请求 p2，
 * 且已返回过的作品 id 要被过滤掉。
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

    @Test
    fun consecutiveSearchesAdvanceToNextPageAndSkipSeenIds() {
        val calls = mutableListOf<Int>()
        // 每次返回不同 id 的一批，模拟 Pixiv 第 N 页。
        val fakeSearch: (String, Int) -> AgentModelClient.ToolResult = { tag, page ->
            calls += page
            toolResult(result(tag, (1..24).map { "p${page}-$it" }))
        }
        val args = JSONObject()
            .put("query", "paging-test-character")
            .put("source", "pixiv")
            .put("pixiv_query", "paging-test-character")
            .put("max_results", 24)
            .put("fresh", true)

        val first = ImageSearch.execute(
            args = args,
            pixivEnabled = true,
            pixivSearch = fakeSearch,
            commonsSearch = { _, _ -> emptyList() },
            webSearch = null,
        )
        val firstWorks = ImageSearchResult.decode(first.command)?.works.orEmpty()
        assertEquals(24, firstWorks.size)
        assertEquals(listOf(1), calls)
        assertTrue(firstWorks.all { it.id.startsWith("p1-") })

        // 第二次：同一关键词、不带 fresh
        val second = ImageSearch.execute(
            args = JSONObject()
                .put("query", "paging-test-character")
                .put("source", "pixiv")
                .put("pixiv_query", "paging-test-character")
                .put("max_results", 24),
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
}
