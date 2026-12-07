package io.github.mangi.eta.agent.web

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁定「显式页码」（image_search 的 page 参数）这一层的契约。
 *
 * 为什么必须补这一组：真机实测（2026-12-07）发现三个源对非法页码的反应完全不同——
 *   - Danbooru 的 `page=0` / `page=-1` 不报错，**静默返回第 1 页**；
 *   - 越界返回 `[]`（HTTP 200），与「这个词真的没图」结构完全一致；
 *   - Safebooru 的 `pid` 从 0 起，越界同样是空数组；
 *   - Pixiv 的 `p` 超出真实末页后返回**末页重复内容**，没有任何越界信号。
 * 所以页码校验、越界判定、每页条数都必须由 App 侧负责，不能交给服务端兜底。
 */
class ImageSearchDirectPageTest {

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

    private class Rec {
        val tags = mutableListOf<String>()
        val limits = mutableListOf<Int>()
        val pages = mutableListOf<Int>()
        var countCalls = 0
    }

    private fun run(
        rec: Rec,
        source: String = "danbooru",
        page: Int? = null,
        query: String = "dptest",
        booruQuery: String? = null,
        rating: String? = null,
        maxResults: Int = 24,
        /** 服务端真实总数；null 表示计数接口失败（模拟网络故障）。 */
        total: Int? = null,
        perPage: Int = 24,
        fail: Boolean = false,
    ): AgentModelClient.ToolResult {
        val args = JSONObject().put("query", query).put("source", source).put("max_results", maxResults)
        if (page != null) args.put("page", page)
        if (booruQuery != null) args.put("booru_query", booruQuery)
        if (rating != null) args.put("rating", rating)
        return ImageSearch.execute(
            args = args,
            pixivEnabled = true,
            pixivSearch = { _, _ -> error("显式页码不应调用 Pixiv") },
            commonsSearch = { _, _, _ -> error("显式页码不应调用 Commons") },
            webSearch = null,
            booruSearch = { tag, limit, pid ->
                rec.tags += tag
                rec.limits += limit
                rec.pages += pid
                if (fail) throw WebRequestException("IMAGE_SOURCE_UNAVAILABLE", "boom")
                (1..perPage).map { work("sb-$tag-$pid-$it") }
            },
            danbooruSearch = { tag, limit, pg, _ ->
                rec.tags += tag
                rec.limits += limit
                rec.pages += pg
                if (fail) throw WebRequestException("IMAGE_SOURCE_UNAVAILABLE", "boom")
                (1..perPage).map { work("$tag-$pg-$it") }
            },
            danbooruCount = { _, _, _ ->
                rec.countCalls += 1
                total ?: throw WebRequestException("IMAGE_SOURCE_UNAVAILABLE", "count down")
            },
        )
    }

    private fun content(result: AgentModelClient.ToolResult) = JSONObject(result.content)

    // ── Danbooru：页码直传 ────────────────────────────────────────────────

    @Test
    fun danbooruPageIsPassedThroughVerbatim() {
        val rec = Rec()
        run(rec, page = 5, total = 372)
        assertEquals("Danbooru 的 page 从 1 起，第 5 页就该请求 5", listOf(5), rec.pages)
        assertEquals("手动分页每页固定 24", listOf(24), rec.limits)
    }

    @Test
    fun danbooruReportsTotalPagesFromCount() {
        val rec = Rec()
        val result = run(rec, page = 5, total = 372)
        val body = content(result)
        assertEquals(5, body.optInt("page"))
        // 372 / 24 = 15.5 → 16 页。实测该标签第 16 页正好 12 条、第 17 页为空。
        assertEquals(16, body.optInt("total_pages"))
        assertEquals("ok", body.optString("danbooru_status"))
        assertEquals("成功时不应带 code", "", body.optString("code"))
    }

    @Test
    fun danbooruPageBeyondTotalIsOutOfRange() {
        val rec = Rec()
        val result = run(rec, page = 17, total = 372, perPage = 0)
        val body = content(result)
        assertEquals("page_out_of_range", body.optString("code"))
        assertEquals("16 页的词要求第 17 页，必须明确说越界，而不是说这个词没图", 0, body.optInt("count"))
    }

    @Test
    fun danbooruOutOfRangeStillWorksWhenCountFails() {
        val rec = Rec()
        // total=null → 计数接口抛异常，被降级成「没有总数」。
        val result = run(rec, page = 3, total = null, perPage = 0)
        val body = content(result)
        assertEquals("没有总数时，第 1 页之后的空结果只能保守判越界", "page_out_of_range", body.optString("code"))
        assertTrue("total_pages 必须是 null 而不是 0", body.isNull("total_pages"))
    }

    @Test
    fun danbooruFirstPageEmptyIsEmptyNotOutOfRange() {
        val rec = Rec()
        val result = run(rec, page = 1, total = 0, perPage = 0)
        val body = content(result)
        assertEquals("第 1 页空 = 这个词没图，不是页码越界", "danbooru_empty", body.optString("code"))
        assertEquals("empty", body.optString("danbooru_status"))
    }

    @Test
    fun danbooruFailureIsReportedAsNetworkError() {
        val rec = Rec()
        val result = run(rec, page = 2, fail = true)
        val body = content(result)
        assertEquals("danbooru_failed", body.optString("code"))
        assertEquals("failed", body.optString("danbooru_status"))
        assertEquals("失败不能触发计数请求", 0, rec.countCalls)
    }

    // ── Safebooru：pid = page - 1 ─────────────────────────────────────────

    @Test
    fun safebooruFirstPageMapsToPidZero() {
        val rec = Rec()
        run(rec, source = "booru", page = 1)
        assertEquals("Safebooru 的 pid 从 0 起", listOf(0), rec.pages)
    }

    @Test
    fun safebooruThirdPageMapsToPidTwo() {
        val rec = Rec()
        run(rec, source = "booru", page = 3, query = "shorekeeper_(wuthering_waves)")
        assertEquals(listOf(2), rec.pages)
        assertEquals("Safebooru 单页固定 24", listOf(24), rec.limits)
    }

    @Test
    fun safebooruEmptyBeyondFirstPageIsOutOfRange() {
        val rec = Rec()
        val result = run(rec, source = "booru", page = 5, perPage = 0)
        assertEquals("page_out_of_range", content(result).optString("code"))
    }

    @Test
    fun safebooruEmptyOnFirstPageIsEmpty() {
        val rec = Rec()
        val result = run(rec, source = "booru", page = 1, perPage = 0)
        assertEquals("booru_empty", content(result).optString("code"))
    }

    @Test
    fun safebooruManualPageUsesOnlyFirstCandidateTag() {
        val rec = Rec()
        // 带括号的标签有两个候选（完整标签 / 去括号裸词）。手动分页必须只打第一个，
        // 否则「第 3 页」在多个标签上各有一份含义。
        run(rec, source = "booru", page = 2, query = "kafka_(honkai:_star_rail)")
        assertEquals(1, rec.tags.size)
        assertEquals("kafka_(honkai:_star_rail)", rec.tags.single())
    }

    // ── 不支持直接分页的组合 ──────────────────────────────────────────────

    @Test
    fun autoWithPageRequiresExplicitSource() {
        val rec = Rec()
        val result = run(rec, source = "auto", page = 2)
        assertEquals("page_requires_source", content(result).optString("code"))
        assertTrue("不能静默忽略 page 去跑自动翻页", rec.pages.isEmpty())
    }

    @Test
    fun webWithPageRequiresExplicitSource() {
        val rec = Rec()
        val result = run(rec, source = "web", page = 2)
        assertEquals("page_requires_source", content(result).optString("code"))
        assertTrue(rec.pages.isEmpty())
    }

    @Test
    fun pixivWithPageIsRejectedNotSilentlyIgnored() {
        val rec = Rec()
        val result = run(rec, source = "pixiv", page = 2)
        // Pixiv 超出真实末页会返回末页重复内容，本版不做手动分页，必须明确拒绝。
        assertEquals("page_unsupported_for_source", content(result).optString("code"))
        assertTrue(rec.pages.isEmpty())
    }

    // ── 页码边界 ─────────────────────────────────────────────────────────

    @Test
    fun pageZeroIsRejectedBeforeReachingProvider() {
        val rec = Rec()
        val result = run(rec, page = 0)
        assertEquals("page_out_of_range", content(result).optString("code"))
        assertTrue("Danbooru 会把 page=0 静默当成第 1 页，绝不能交给它", rec.pages.isEmpty())
    }

    @Test
    fun pageAboveMaximumIsRejected() {
        val rec = Rec()
        val result = run(rec, page = 1001)
        assertEquals("page_out_of_range", content(result).optString("code"))
        assertTrue(rec.pages.isEmpty())
    }

    // ── 与既有自动翻页的隔离 ──────────────────────────────────────────────

    @Test
    fun manualPageDoesNotAdvanceAutoCursor() {
        val rec = Rec()
        val unique = "cursor-isolation-probe"
        // 先手动翻到第 4 页
        run(rec, page = 4, query = unique, total = 240)
        // 再用同样的词走自动翻页：自动游标必须还在起点，第一次请求应是 page=1
        run(rec, page = null, query = unique)
        assertEquals("手动分页不能写自动游标", listOf(4, 1), rec.pages)
    }

    @Test
    fun maxResultsDoesNotShiftManualPageWindow() {
        val rec = Rec()
        // Danbooru 的偏移是 (page-1)*limit；如果让 max_results 参与手动分页，
        // 同一个 page 值就会指向不同位置，页码立刻不可复现。
        run(rec, page = 3, maxResults = 5, total = 240)
        assertEquals(listOf(24), rec.limits)
    }

    @Test
    fun manualPageCarriesRatingThrough() {
        val rec = Rec()
        val args = JSONObject().put("query", "dptest-rating").put("source", "danbooru")
            .put("max_results", 24).put("page", 2).put("rating", "explicit")
        var seen: DanbooruSearch.Rating? = null
        ImageSearch.execute(
            args = args, pixivEnabled = true,
            pixivSearch = { _, _ -> error("no pixiv") },
            commonsSearch = { _, _, _ -> error("no commons") },
            webSearch = null,
            booruSearch = { _, _, _ -> error("no booru") },
            danbooruSearch = { _, _, _, rating -> seen = rating; listOf(work("r1")) },
            danbooruCount = { _, _, _ -> 100 },
        )
        assertEquals("手动分页必须原样传递分级，否则 R-18 会串到全年龄", DanbooruSearch.Rating.Explicit, seen)
    }
}
