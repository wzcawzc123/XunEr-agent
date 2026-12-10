package io.github.mangi.eta.agent.web

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `source=e621` 的分流契约。
 *
 * 与 Konachan 同一套独立分支（不进 auto、不碰自动翻页状态机），但有两处不同：
 *  - **分级是真实可用的**（e621 三档都有内容），默认 [E621Search.Rating.Safe]；
 *  - 不像 Konachan 那样拒绝非 general，而是把分级透传给源。
 */
class ImageSearchE621Test {

    private fun work(id: String) = ImageSearchWork(
        id = "e621:$id",
        title = "t$id",
        artist = "",
        thumbnail = "https://static1.e621.net/data/sample/$id.jpg",
        pages = 1,
        width = 100,
        height = 100,
        sourceUrl = "https://e621.net/posts/$id",
    )

    private class Rec {
        val tags = mutableListOf<String>()
        val limits = mutableListOf<Int>()
        val pages = mutableListOf<Int>()
        val ratings = mutableListOf<E621Search.Rating>()
        val variants = mutableListOf<Boolean>()
    }

    private fun run(
        args: JSONObject,
        rec: Rec = Rec(),
        e621Search: ((String, Int, Int, E621Search.Rating, Boolean) -> List<ImageSearchWork>)? =
            { tag, limit, page, rating, variants ->
                rec.tags += tag
                rec.limits += limit
                rec.pages += page
                rec.ratings += rating
                rec.variants += variants
                (1..2).map { work("$tag-$page-$it") }
            },
    ): AgentModelClient.ToolResult = ImageSearch.execute(
        args = args,
        pixivEnabled = true,
        pixivSearch = { _, _ -> error("e621 分支不应调用 Pixiv") },
        commonsSearch = { _, _, _ -> error("e621 分支不应调用 Commons") },
        webSearch = null,
        booruSearch = { _, _, _ -> error("e621 分支不应调用 Safebooru") },
        danbooruSearch = { _, _, _, _ -> error("e621 分支不应调用 Danbooru") },
        danbooruCount = { _, _, _ -> error("e621 分支不应调用 Danbooru 计数") },
        konachanSearch = { _, _, _, _ -> error("e621 分支不应调用 Konachan") },
        e621Search = e621Search,
    )

    private fun content(result: AgentModelClient.ToolResult) = JSONObject(result.content)

    @Test
    fun returnsWorksWithE621StatusAndDefaultsToSafe() {
        val rec = Rec()
        val result = run(JSONObject().put("query", "landscape").put("source", "e621"), rec)

        val json = content(result)
        assertTrue(json.getBoolean("ok"))
        assertEquals("ok", json.getString("e621_status"))
        assertEquals(2, json.getInt("count"))
        // 关键：默认必须全年龄，e621 默认查询会返回 explicit
        assertEquals(listOf(E621Search.Rating.Safe), rec.ratings)
        assertEquals(listOf(1), rec.pages)
        assertFalse(json.has("page"))
    }

    @Test
    fun forwardsExplicitRating() {
        val rec = Rec()
        run(JSONObject().put("query", "x").put("source", "e621").put("rating", "explicit"), rec)

        assertEquals(listOf(E621Search.Rating.Explicit), rec.ratings)
    }

    @Test
    fun forwardsExplicitPageAndVariants() {
        val rec = Rec()
        val result = run(
            JSONObject().put("query", "x").put("source", "e621").put("page", 3).put("variants", true),
            rec,
        )

        assertEquals(listOf(3), rec.pages)
        assertEquals(listOf(true), rec.variants)
        assertEquals(3, content(result).getInt("page"))
    }

    @Test
    fun prefersExplicitBooruQuery() {
        val rec = Rec()
        run(JSONObject().put("query", "landscape").put("source", "e621").put("booru_query", "scenic"), rec)

        assertEquals(listOf("scenic"), rec.tags)
    }

    @Test
    fun rejectsPageOutOfRange() {
        val rec = Rec()
        val result = run(JSONObject().put("query", "x").put("source", "e621").put("page", 0), rec)

        assertEquals("page_out_of_range", content(result).getString("code"))
        assertTrue(rec.tags.isEmpty())
    }

    @Test
    fun emptyFirstPageIsEmpty_notOutOfRange() {
        val result = run(
            JSONObject().put("query", "x").put("source", "e621"),
            e621Search = { _, _, _, _, _ -> emptyList() },
        )

        val json = content(result)
        assertEquals("e621_empty", json.getString("code"))
        assertEquals("empty", json.getString("e621_status"))
    }

    @Test
    fun emptyLaterPageIsOutOfRange() {
        val result = run(
            JSONObject().put("query", "x").put("source", "e621").put("page", 4),
            e621Search = { _, _, _, _, _ -> emptyList() },
        )

        assertEquals("page_out_of_range", content(result).getString("code"))
    }

    @Test
    fun sourceFailureIsReportedAsFailed() {
        val result = run(
            JSONObject().put("query", "x").put("source", "e621"),
            e621Search = { _, _, _, _, _ -> throw WebRequestException("IMAGE_SOURCE_UNAVAILABLE", "boom") },
        )

        val json = content(result)
        assertFalse(json.getBoolean("ok"))
        assertEquals("e621_failed", json.getString("code"))
        assertEquals("failed", json.getString("e621_status"))
    }

    @Test
    fun missingSourceIsReportedAsUnavailable() {
        val result = run(JSONObject().put("query", "x").put("source", "e621"), e621Search = null)

        val json = content(result)
        assertFalse(json.getBoolean("ok"))
        assertEquals("e621_unavailable", json.getString("code"))
    }

    @Test
    fun userCancellationPropagates() {
        val thrown = runCatching {
            run(
                JSONObject().put("query", "x").put("source", "e621"),
                e621Search = { _, _, _, _, _ -> throw WebRequestException("WEB_CANCELLED", "cancelled") },
            )
        }.exceptionOrNull()

        assertTrue(thrown is WebRequestException)
        assertEquals("WEB_CANCELLED", (thrown as WebRequestException).code)
    }

    @Test
    fun contentCarriesE621WorksAndSourceLabel() {
        val result = run(JSONObject().put("query", "landscape").put("source", "e621"))

        val works = content(result).getJSONArray("works")
        assertEquals(2, works.length())
        assertEquals("e621", works.getJSONObject(0).getString("source"))
    }
}
