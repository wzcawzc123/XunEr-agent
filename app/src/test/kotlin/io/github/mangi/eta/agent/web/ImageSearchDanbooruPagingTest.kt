package io.github.mangi.eta.agent.web

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁死 Danbooru 的翻页与分级传递。
 *
 * 为什么必须补：Safebooru 上一版就是因为翻页没有测试覆盖，真机上连续搜两次返回同一批
 * （pid 当成了条目偏移、翻页 key 绑了可选参数），过了好几轮才发现。
 *
 * 两个与 Safebooru 不同的点，正是最容易抄错的：
 *   1. **Danbooru 的 page 从 1 开始**（Safebooru 的 pid 从 0 开始）
 *   2. rating 要原样传到数据源，不能丢
 */
class ImageSearchDanbooruPagingTest {

    private fun work(id: String) = ImageSearchWork(
        id = "danbooru:$id",
        title = "t",
        artist = "a",
        thumbnail = "https://cdn.donmai.us/preview/$id.jpg",
        pages = 1,
        width = 100,
        height = 100,
        sourceUrl = "https://danbooru.donmai.us/posts/$id",
        originalUrl = "https://cdn.donmai.us/original/$id.jpg",
    )

    private class Recorder {
        val pages = mutableListOf<Int>()
        val ratings = mutableListOf<DanbooruSearch.Rating>()
        var seq = 0
    }

    private fun run(
        query: String,
        rating: String?,
        rec: Recorder,
    ): AgentModelClient.ToolResult {
        val args = JSONObject().put("query", query).put("source", "danbooru").put("max_results", 24)
        if (rating != null) args.put("rating", rating)
        return ImageSearch.execute(
            args = args,
            pixivEnabled = false,
            pixivSearch = { _, _ -> error("source=danbooru 不应调用 Pixiv") },
            commonsSearch = { _, _, _ -> error("source=danbooru 不应调用 Commons") },
            webSearch = null,
            booruSearch = { _, _, _ -> error("source=danbooru 不应调用 Safebooru") },
            danbooruSearch = { tag, _, page, r ->
                rec.pages += page
                rec.ratings += r
                rec.seq += 1
                listOf(work("$tag-$page-${rec.seq}"))
            },
        )
    }

    @Test
    fun firstSearchStartsFromPageOne() {
        val rec = Recorder()
        run("aaa1db 叶瞬光", "general", rec)
        assertEquals("Danbooru 的页码从 1 开始，不是 0", listOf(1), rec.pages)
    }

    @Test
    fun sameQueryAdvancesPage() {
        val rec = Recorder()
        val q = "bbb2db 叶瞬光"
        run(q, "general", rec)
        run(q, "general", rec)
        run(q, "general", rec)
        assertEquals("同 query 连续搜索必须逐页前进", listOf(1, 2, 3), rec.pages)
    }

    @Test
    fun differentQueryRestartsFromPageOne() {
        val rec = Recorder()
        run("ccc3db 叶瞬光", "general", rec)
        run("ddd4db 叶瞬光", "general", rec)
        assertEquals("换 query 就是新的一轮，必须从第 1 页开始", listOf(1, 1), rec.pages)
    }

    @Test
    fun ratingIsPassedThroughToSource() {
        val rec = Recorder()
        run("eee5db 叶瞬光", "explicit", rec)
        assertEquals(listOf(DanbooruSearch.Rating.Explicit), rec.ratings)

        val rec2 = Recorder()
        run("fff6db 叶瞬光", null, rec2)
        assertEquals("不传 rating 时必须是 general，不能默认放开", listOf(DanbooruSearch.Rating.General), rec2.ratings)
    }

    @Test
    fun resultsAreReturnedAsWorksInPayload() {
        val rec = Recorder()
        val result = run("ggg7db 叶瞬光", "general", rec)
        val payload = ImageSearchResult.decode(result.command)
        val ids = payload?.works?.map { it.id }.orEmpty()
        assertTrue("Danbooru 结果要进 command 负载（卡片据此渲染）：$ids", ids.any { it.startsWith("danbooru:") })
        assertEquals("danbooruStatus 应标记为 ok", "ok", payload?.danbooruStatus)
    }
}
