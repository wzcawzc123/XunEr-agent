package io.github.mangi.eta.agent.web

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁死 Safebooru 的翻页语义。
 *
 * 真机取证：source=booru 连续搜两次「叶瞬光」，第二次返回的 24 张与第一次**完全相同**。
 * 原因有两层：
 *   1. 我拿「剩余条数」当页码累加（pid 是页码，不是条目偏移）→ 直接跳到 pid=24 空页；
 *      但空页不会重复，所以真正触发重复的是第 2 条：
 *   2. 翻页 key 绑定了 booru_query，模型一次传一次不传 → key 变化 → 进度清零 → pid 回到 0。
 *
 * 这组测试把两条都钉住：同 query 连续调用必须 page=0、1、2…，且与 booru_query 是否提供无关。
 */
class ImageSearchBooruPagingTest {

    private fun work(id: String) = ImageSearchWork(
        id = "safebooru:$id",
        title = "t",
        artist = "a",
        thumbnail = "https://safebooru.org/thumb/$id.jpg",
        pages = 1,
        width = 100,
        height = 100,
        sourceUrl = "https://safebooru.org/index.php?page=post&s=view&id=$id",
        originalUrl = "https://safebooru.org/images/$id.jpg",
    )

    /** 跑一次 source=booru 的搜索，记录回传的页码。 */
    private fun runOnce(
        query: String,
        booruQuery: String?,
        pages: MutableList<Int>,
        counter: MutableList<Int>,
    ) {
        val args = JSONObject()
            .put("query", query)
            .put("source", "booru")
            .put("max_results", 24)
        if (booruQuery != null) args.put("booru_query", booruQuery)

        ImageSearch.execute(
            args = args,
            pixivEnabled = false,
            pixivSearch = { _, _ -> error("source=booru 不应调用 Pixiv") },
            commonsSearch = { _, _, _ -> error("source=booru 不应调用 Commons") },
            webSearch = null,
            booruSearch = { tag, _, page ->
                pages += page
                val seq = counter.firstOrNull() ?: 0
                counter[0] = seq + 1
                // 每页返回不同的 id，模拟真实翻页
                listOf(work("$tag-$page-$seq"))
            },
        )
    }

    @Test
    fun sameQueryAdvancesPageIndexAcrossCalls() {
        val pages = mutableListOf<Int>()
        val counter = mutableListOf(0)
        // 注意：pagingKeyOf 只取 query 的前两个词，所以两个用例若前缀相同会共用翻页状态。
        val query = "aaa1test 叶瞬光"

        runOnce(query, "ye_shunguang", pages, counter)
        runOnce(query, "ye_shunguang", pages, counter)
        runOnce(query, "ye_shunguang", pages, counter)

        assertEquals("同 query 连续搜索必须逐页前进", listOf(0, 1, 2), pages)
    }

    @Test
    fun booruQueryFlappingDoesNotResetPaging() {
        val pages = mutableListOf<Int>()
        val counter = mutableListOf(0)
        val query = "bbb2test 叶瞬光"

        // 模型常见的抖动：第一次给了 booru_query，第二次没给。
        runOnce(query, "ye_shunguang", pages, counter)
        runOnce(query, null, pages, counter)

        assertEquals("booru_query 的有无不能让翻页进度归零", listOf(0, 1), pages)
    }

    @Test
    fun differentQueryStartsFromFirstPage() {
        val pages = mutableListOf<Int>()
        val counter = mutableListOf(0)

        runOnce("ccc3test 叶瞬光", null, pages, counter)
        runOnce("ddd4test 叶瞬光", null, pages, counter)

        assertEquals("换 query 就是新的一轮，必须从第 0 页开始", listOf(0, 0), pages)
    }

    @Test
    fun pageZeroIsUsedWhenBooruIsTopUp() {
        // auto 模式补量：Pixiv 只给 1 条（少于阈值 3），此时 booru 从第 0 页补
        val pages = mutableListOf<Int>()
        val counter = mutableListOf(0)
        val result = ImageSearch.execute(
            // subject_type=acg_character 才会让 auto 走 Pixiv；否则这条 query 不含二次元词，
            // 按设计直接落 Commons，测不到「两源合并」。
            args = JSONObject().put("query", "eee5test 叶瞬光").put("max_results", 24)
                .put("subject_type", "acg_character"),
            pixivEnabled = true,
            // Pixiv 的结果在 ToolResult.command（展示负载），不是 content——
            // 引擎走 ImageSearchResult.decode(command)，放错字段会被当作无效响应。
            pixivSearch = { _, _ ->
                val payload = ImageSearchResult(
                    query = "eee5test 叶瞬光",
                    works = listOf(
                        ImageSearchWork(
                            id = "1",
                            title = "t",
                            artist = "a",
                            thumbnail = "https://i.pximg.net/a.jpg",
                            pages = 1,
                            width = 100,
                            height = 100,
                        ),
                    ),
                )
                AgentModelClient.ToolResult(
                    content = """{"ok":true}""",
                    command = payload.encode(),
                )
            },
            commonsSearch = { _, _, _ -> emptyList() },
            webSearch = null,
            booruSearch = { tag, _, page ->
                pages += page
                val seq = counter.firstOrNull() ?: 0
                counter[0] = seq + 1
                listOf(work("$tag-$page-$seq"))
            },
        )
        assertTrue("补量时 booru 必须被唤起", pages.isNotEmpty())
        assertEquals("补量从第 0 页开始", 0, pages.first())
        // 完整作品（含 id）在 command 的负载里；content 只有给模型看的 title/artist/url 摘要。
        val payload = ImageSearchResult.decode(result.command)
        val ids = payload?.works?.map { it.id }.orEmpty()
        assertTrue("补量结果里必须有 booru 条目：$ids", ids.any { it.startsWith("safebooru:") })
        assertTrue("原有的 Pixiv 条目也要保留：$ids", ids.any { !it.startsWith("safebooru:") })
    }
}
