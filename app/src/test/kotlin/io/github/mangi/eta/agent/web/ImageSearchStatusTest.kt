package io.github.mangi.eta.agent.web

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁死「图源失败」与「图源没内容」的区分，以及状态字段对模型可见。
 *
 * 为什么必须补：5.15.0 真机上 `source=danbooru` 因网络不通返回的是 5 条网页链接，
 * content 里既没有 danbooru_status 也没有失败提示，卡片标题写「相关来源」——
 * 三者叠在一起，看起来和「Danbooru 没有这个角色的图」完全一样。
 * 我当时据此写下了「鸣潮在 Danbooru 几乎没有 tag」的错误结论
 * （实测该标签有 63k 帖、角色标签几千到一万）。
 *
 * 所以这里的断言分两层：
 *   1. content 必须带 booru_status / danbooru_status（只写进 command 等于模型看不到）
 *   2. failed（网络）与 empty（没图）必须是不同的 code
 */
class ImageSearchStatusTest {

    private fun pixivWork(id: String) = ImageSearchWork(
        id = id, title = "pixiv-$id", artist = "a",
        thumbnail = "https://i.pximg.net/thumb/$id.jpg", pages = 1,
    )

    private fun commonsWork(id: String) = ImageSearchWork(
        id = "commons:$id", title = "commons-$id", artist = "a",
        thumbnail = "https://upload.wikimedia.org/thumb/$id.jpg", pages = 1,
        sourceUrl = "https://commons.wikimedia.org/wiki/File:$id.jpg",
    )

    private fun safebooruWork(id: String) = ImageSearchWork(
        id = "safebooru:$id", title = "safebooru-$id", artist = "",
        thumbnail = "https://safebooru.org/thumb/$id.jpg", pages = 1,
        sourceUrl = "https://safebooru.org/index.php?page=post&s=view&id=$id",
    )

    private fun danbooruWork(id: String) = ImageSearchWork(
        id = "danbooru:$id", title = "danbooru-$id", artist = "a",
        thumbnail = "https://cdn.donmai.us/preview/$id.jpg", pages = 1,
        sourceUrl = "https://danbooru.donmai.us/posts/$id",
    )

    private fun toolResult(r: ImageSearchResult) = AgentModelClient.ToolResult(
        content = JSONObject().put("ok", true).toString(),
        command = r.encode(),
    )

    private fun args(query: String, source: String, fresh: Boolean = true) = JSONObject().apply {
        put("query", query)
        put("source", source)
        put("max_results", 24)
        if (fresh) put("fresh", true)
    }

    /** webSearch 假实现：返回一条链接，用来验证「失败 + 有链接」同时成立时的表现。 */
    private val oneLink: (JSONObject) -> String = {
        JSONObject().put("code", "WEB_OK").put("ok", true)
            .put("results", org.json.JSONArray().put(
                JSONObject().put("title", "example").put("url", "https://example.com/page"),
            ))
            .toString()
    }

    private fun content(result: AgentModelClient.ToolResult) = JSONObject(result.content)

    /** 跑一次只查 Danbooru 的搜索；[search] 决定数据源行为。 */
    private fun runDanbooru(
        query: String,
        webSearch: ((JSONObject) -> String)? = null,
        search: (String, Int, Int, DanbooruSearch.Rating) -> List<ImageSearchWork>,
    ) = ImageSearch.execute(
        args = args(query, "danbooru"),
        pixivEnabled = false,
        pixivSearch = { _, _ -> error("source=danbooru 不应调用 Pixiv") },
        commonsSearch = { _, _, _ -> error("source=danbooru 不应调用 Commons") },
        webSearch = webSearch,
        booruSearch = { _, _, _ -> error("source=danbooru 不应调用 Safebooru") },
        danbooruSearch = search,
    )

    @Test
    fun danbooruNetworkFailureIsReportedToModel() {
        val result = runDanbooru("ss1 鸣潮") { _, _, _, _ ->
            throw WebRequestException("IMAGE_SOURCE_UNAVAILABLE", "Danbooru 暂不可用", 503)
        }
        val json = content(result)
        assertEquals("danbooru 失败必须对模型可见：$json", "failed", json.optString("danbooru_status"))
        assertEquals("失败要有专门 code，不能退化成 links", "danbooru_failed", json.optString("code"))
        assertEquals("一个图都没有时 count 必须是 0", 0, json.optInt("count"))
    }

    @Test
    fun danbooruFailureStillExposesFallbackLinks() {
        val result = runDanbooru("ss2 鸣潮", webSearch = oneLink) { _, _, _, _ ->
            throw WebRequestException("IMAGE_SOURCE_UNAVAILABLE", "Danbooru 暂不可用", 503)
        }
        val json = content(result)
        assertEquals("失败原因优先于「给了链接」", "danbooru_failed", json.optString("code"))
        assertEquals("failed", json.optString("danbooru_status"))
        assertTrue(
            "兜底链接仍要保留，不能因为报错就丢掉：$json",
            json.optJSONArray("results")?.length() == 1,
        )
    }

    @Test
    fun danbooruEmptyIsNotFailure() {
        val result = runDanbooru("ss3 不存在的标签") { _, _, _, _ -> emptyList() }
        val json = content(result)
        assertEquals("查得到但没结果 = empty，不是 failed", "empty", json.optString("danbooru_status"))
        assertEquals("empty 与 failed 必须是不同 code", "danbooru_empty", json.optString("code"))
    }

    @Test
    fun danbooruUnavailableSourceIsReported() {
        val result = ImageSearch.execute(
            args = args("ss4 鸣潮", "danbooru"),
            pixivEnabled = false,
            pixivSearch = { _, _ -> error("不应调用 Pixiv") },
            commonsSearch = { _, _, _ -> error("不应调用 Commons") },
            webSearch = null,
            booruSearch = { _, _, _ -> error("不应调用 Safebooru") },
            danbooruSearch = null,
        )
        val json = content(result)
        assertEquals("unavailable", json.optString("danbooru_status"))
        assertEquals("danbooru_unavailable", json.optString("code"))
    }

    @Test
    fun safebooruFailureIsReported() {
        val result = ImageSearch.execute(
            args = args("ss5 鸣潮", "booru"),
            pixivEnabled = false,
            pixivSearch = { _, _ -> error("source=booru 不应调用 Pixiv") },
            commonsSearch = { _, _, _ -> error("source=booru 不应调用 Commons") },
            webSearch = null,
            booruSearch = { _, _, _ ->
                throw WebRequestException("IMAGE_SOURCE_UNAVAILABLE", "Safebooru 暂不可用", 503)
            },
            danbooruSearch = { _, _, _, _ -> error("source=booru 不应调用 Danbooru") },
        )
        val json = content(result)
        assertEquals("failed", json.optString("booru_status"))
        assertEquals("booru_failed", json.optString("code"))
    }

    @Test
    fun successfulSearchStillCarriesStatus() {
        // 只测失败路径会漏掉这个：成功分支原来根本不输出状态字段。
        val result = runDanbooru("ss6 鸣潮") { tag, _, _, _ -> listOf(danbooruWork("$tag-1")) }
        val json = content(result)
        assertEquals("ok", json.optString("danbooru_status"))
        assertNotNull("成功时也要能从 content 读到状态", json.opt("danbooru_status"))
        assertTrue(json.optJSONArray("works")!!.length() > 0)
    }

    @Test
    fun sourceLabelMatchesActualSource() {
        val result = runDanbooru("ss7 鸣潮") { tag, _, _, _ -> listOf(danbooruWork("$tag-1")) }
        val work = content(result).optJSONArray("works")!!.optJSONObject(0)!!
        assertEquals("Danbooru 结果曾被标成 Wikimedia Commons", "Danbooru", work.optString("source"))

        val booru = ImageSearch.execute(
            args = args("ss8 鸣潮", "booru"),
            pixivEnabled = false,
            pixivSearch = { _, _ -> error("不应调用 Pixiv") },
            commonsSearch = { _, _, _ -> error("不应调用 Commons") },
            webSearch = null,
            booruSearch = { _, _, _ -> listOf(safebooruWork("1")) },
            danbooruSearch = null,
        )
        val booruWork = content(booru).optJSONArray("works")!!.optJSONObject(0)!!
        assertEquals("Safebooru", booruWork.optString("source"))
    }

    @Test
    fun pixivAndCommonsLabelsArePreserved() {
        // source=auto 且没识别出角色时不会走 Pixiv（只有 explicitlyRequested 或 categoryMatch 才走），
        // 所以要显式指定 pixiv 才能验证它的来源标注。
        val pixiv = ImageSearch.execute(
            args = args("ss9 通用图", "pixiv"),
            pixivEnabled = true,
            pixivSearch = { _, _ -> toolResult(ImageSearchResult("ss9", works = listOf(pixivWork("111")))) },
            commonsSearch = { _, _, _ -> emptyList() },
            webSearch = null,
            booruSearch = null,
            danbooruSearch = null,
        )
        val pixivWorks = content(pixiv).optJSONArray("works")!!
        val pixivLabels = (0 until pixivWorks.length()).map { pixivWorks.optJSONObject(it)!!.optString("source") }
        assertTrue("Pixiv 条目应标 Pixiv：$pixivLabels", pixivLabels.contains("Pixiv"))

        val commons = ImageSearch.execute(
            args = args("ss10 通用图", "auto", fresh = true),
            pixivEnabled = false,
            pixivSearch = { _, _ -> error("pixivEnabled=false 不应调用 Pixiv") },
            commonsSearch = { _, _, _ -> listOf(commonsWork("2")) },
            webSearch = null,
            booruSearch = null,
            danbooruSearch = null,
        )
        val commonsWorks = content(commons).optJSONArray("works")!!
        val commonsLabels = (0 until commonsWorks.length()).map {
            commonsWorks.optJSONObject(it)!!.optString("source")
        }
        assertTrue("Commons 条目应标 Wikimedia Commons：$commonsLabels", commonsLabels.contains("Wikimedia Commons"))
    }
}
