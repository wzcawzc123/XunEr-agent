package io.github.mangi.eta.agent.web

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `source=konachan` 的分流契约。
 *
 * Konachan 是独立分支：不进 auto、不参与 Pixiv 类别判断、不碰自动翻页状态机。
 * 这里锁住三件容易出错的事：
 *  1. 走 konachan 时**不能**惊动其它任何图源（否则会把结果搅在一起）；
 *  2. `rating` 对全年龄镜像无意义，非 general 必须显式拒绝而不是静默忽略
 *     （静默忽略会让模型声称「我搜了 R-18」）；
 *  3. 越界与「没图」的区分口径与 Safebooru 一致：第 1 页空 = 没图，其它页空 = 越界。
 */
class ImageSearchKonachanTest {

    private fun work(id: String) = ImageSearchWork(
        id = "konachan:$id",
        title = "t$id",
        artist = "a",
        thumbnail = "https://konachan.net/sample/$id.jpg",
        pages = 1,
        width = 100,
        height = 100,
        sourceUrl = "https://konachan.net/post/show/$id",
    )

    private class Rec {
        val tags = mutableListOf<String>()
        val limits = mutableListOf<Int>()
        val pages = mutableListOf<Int>()
        val variants = mutableListOf<Boolean>()
    }

    private fun run(
        args: JSONObject,
        rec: Rec = Rec(),
        konachanSearch: ((String, Int, Int, Boolean) -> List<ImageSearchWork>)? =
            { tag, limit, page, variants ->
                rec.tags += tag
                rec.limits += limit
                rec.pages += page
                rec.variants += variants
                (1..2).map { work("$tag-$page-$it") }
            },
    ): AgentModelClient.ToolResult = ImageSearch.execute(
        args = args,
        pixivEnabled = true,
        pixivSearch = { _, _ -> error("konachan 分支不应调用 Pixiv") },
        commonsSearch = { _, _, _ -> error("konachan 分支不应调用 Commons") },
        webSearch = null,
        booruSearch = { _, _, _ -> error("konachan 分支不应调用 Safebooru") },
        danbooruSearch = { _, _, _, _ -> error("konachan 分支不应调用 Danbooru") },
        danbooruCount = { _, _, _ -> error("konachan 分支不应调用 Danbooru 计数") },
        konachanSearch = konachanSearch,
    )

    private fun content(result: AgentModelClient.ToolResult) = JSONObject(result.content)

    @Test
    fun returnsWorksWithKonachanStatus() {
        val rec = Rec()
        val result = run(JSONObject().put("query", "landscape").put("source", "konachan"), rec)

        val json = content(result)
        assertTrue(json.getBoolean("ok"))
        assertEquals("ok", json.getString("konachan_status"))
        assertEquals(2, json.getInt("count"))
        assertEquals(listOf("landscape"), rec.tags)
        // 不传 page 就是第 1 页，且不写 page 字段（保持与自动翻页一致的 content 形状）
        assertEquals(listOf(1), rec.pages)
        assertFalse(json.has("page"))
    }

    @Test
    fun forwardsExplicitPageAndVariants() {
        val rec = Rec()
        val result = run(
            JSONObject().put("query", "landscape").put("source", "konachan")
                .put("page", 3).put("variants", true),
            rec,
        )

        assertEquals(listOf(3), rec.pages)
        assertEquals(listOf(true), rec.variants)
        assertEquals(3, content(result).getInt("page"))
    }

    @Test
    fun prefersExplicitBooruQuery() {
        val rec = Rec()
        run(
            JSONObject().put("query", "landscape").put("source", "konachan")
                .put("booru_query", "scenic"),
            rec,
        )

        assertEquals(listOf("scenic"), rec.tags)
    }

    @Test
    fun rejectsNonGeneralRatingWithoutCallingTheSource() {
        val rec = Rec()
        val result = run(
            JSONObject().put("query", "x").put("source", "konachan").put("rating", "explicit"),
            rec,
        )

        val json = content(result)
        assertFalse(json.getBoolean("ok"))
        assertEquals("rating_unsupported_for_source", json.getString("code"))
        // 关键：不能静默忽略后照常请求，否则模型会声称搜过 R-18
        assertTrue(rec.tags.isEmpty())
    }

    @Test
    fun rejectsPageOutOfRange() {
        val rec = Rec()
        val result = run(JSONObject().put("query", "x").put("source", "konachan").put("page", 0), rec)

        assertEquals("page_out_of_range", content(result).getString("code"))
        assertTrue(rec.tags.isEmpty())
    }

    @Test
    fun emptyFirstPageIsEmpty_notOutOfRange() {
        val result = run(
            JSONObject().put("query", "x").put("source", "konachan"),
            konachanSearch = { _, _, _, _ -> emptyList() },
        )

        val json = content(result)
        assertEquals("konachan_empty", json.getString("code"))
        assertEquals("empty", json.getString("konachan_status"))
    }

    @Test
    fun emptyLaterPageIsOutOfRange() {
        val result = run(
            JSONObject().put("query", "x").put("source", "konachan").put("page", 4),
            konachanSearch = { _, _, _, _ -> emptyList() },
        )

        assertEquals("page_out_of_range", content(result).getString("code"))
    }

    @Test
    fun sourceFailureIsReportedAsFailed() {
        val result = run(
            JSONObject().put("query", "x").put("source", "konachan"),
            konachanSearch = { _, _, _, _ -> throw WebRequestException("IMAGE_SOURCE_UNAVAILABLE", "boom") },
        )

        val json = content(result)
        assertFalse(json.getBoolean("ok"))
        assertEquals("konachan_failed", json.getString("code"))
        assertEquals("failed", json.getString("konachan_status"))
    }

    @Test
    fun missingSourceIsReportedAsUnavailable() {
        val result = run(JSONObject().put("query", "x").put("source", "konachan"), konachanSearch = null)

        val json = content(result)
        assertFalse(json.getBoolean("ok"))
        assertEquals("konachan_unavailable", json.getString("code"))
    }

    @Test
    fun userCancellationPropagates() {
        val thrown = runCatching {
            run(
                JSONObject().put("query", "x").put("source", "konachan"),
                konachanSearch = { _, _, _, _ -> throw WebRequestException("WEB_CANCELLED", "cancelled") },
            )
        }.exceptionOrNull()

        assertTrue(thrown is WebRequestException)
        assertEquals("WEB_CANCELLED", (thrown as WebRequestException).code)
    }

    @Test
    fun contentCarriesKonachanWorksAndSourceLabel() {
        val result = run(JSONObject().put("query", "landscape").put("source", "konachan"))

        val works = content(result).getJSONArray("works")
        assertEquals(2, works.length())
        assertEquals("Konachan", works.getJSONObject(0).getString("source"))
    }
}
