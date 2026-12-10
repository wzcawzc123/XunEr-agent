package io.github.mangi.eta.agent.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject

/**
 * ImageSearch 的 command 预算契约。
 *
 * 卡片数据走 ToolResult.command，过 IPC 时会被按字符裁到 16000；裁断的 JSON 让 decode 必然失败，
 * 卡片整批静默消失。当前 24 张约 12K 尚在安全区，余量只有 4K——这里锁住「超预算时按条数裁剪、
 * 交出去的始终是完整 JSON」这条防线，防止以后加字段或扩 max_results 时无声踩中。
 */
class ImageSearchCommandBudgetTest {

    private fun work(index: Int, thumbnailChars: Int) = ImageSearchWork(
        id = "danbooru:$index",
        title = "作品 $index",
        artist = "画师 $index",
        thumbnail = "https://cdn.example.com/" + "a".repeat(thumbnailChars) + "/$index.jpg",
        pages = 1,
        width = 1200,
        height = 1600,
        sourceUrl = "https://danbooru.donmai.us/posts/$index",
        license = "CC0",
        originalUrl = "https://cdn.example.com/original/$index.jpg",
    )

    @Test
    fun encodeBudgetStaysBelowIpcTruncationLine() {
        assertTrue(ImageSearchResult.MAX_COMMAND_ENCODE_CHARS < 16_000)
    }

    @Test
    fun encode_truncatesWorksInsteadOfEmittingBrokenJson() {
        val works = List(24) { work(it, thumbnailChars = 1_500) }
        val result = ImageSearchResult(query = "raiden", works = works)

        val encoded = result.encode()
        assertTrue(encoded.length <= ImageSearchResult.MAX_COMMAND_ENCODE_CHARS)

        val decoded = ImageSearchResult.decode(encoded)
        assertNotNull("裁剪后必须仍是可解析的完整 JSON", decoded)
        assertTrue(decoded!!.worksTruncated)
        assertEquals(24, decoded.totalWorks)
        assertTrue(decoded.works.isNotEmpty())
        assertTrue(decoded.works.size < works.size)
        assertEquals(works.first().id, decoded.works.first().id)
    }

    @Test
    fun encode_keepsNormalResultIntact() {
        // 现状规模（24 张、常规直链长度）不得被裁剪，也不得改变既有 round-trip 行为。
        val works = List(24) { work(it, thumbnailChars = 60) }
        val result = ImageSearchResult(query = "raiden", works = works)

        val decoded = ImageSearchResult.decode(result.encode())
        assertNotNull(decoded)
        assertFalse(decoded!!.worksTruncated)
        assertEquals(24, decoded.works.size)
        assertEquals(result, decoded)
    }

    @Test
    fun contentDisclosesTruncationSoModelDoesNotOverclaim() {
        // 真机实测过的问题：模型看到 count=24 就说「24 张」，而卡片只画了 18 张（command 预算裁剪）。
        // content 必须与 command 用同一份，并如实标注裁剪，否则模型会描述卡片上不存在的图。
        val result = ImageSearch.execute(
            args = JSONObject().put("query", "landscape").put("source", "danbooru").put("max_results", 24),
            pixivEnabled = true,
            pixivSearch = { _, _ -> error("source=danbooru 不应调用 Pixiv") },
            commonsSearch = { _, _, _ -> error("source=danbooru 不应调用 Commons") },
            webSearch = null,
            booruSearch = { _, _, _ -> error("source=danbooru 不应调用 Safebooru") },
            danbooruSearch = { _, _, _, _ -> List(24) { work(it, thumbnailChars = 1_500) } },
        )

        val content = JSONObject(result.content)
        assertTrue("裁剪必须对模型可见", content.getBoolean("works_truncated"))
        assertEquals(24, content.getInt("total_works"))
        val shown = content.getInt("count")
        assertTrue("content 的 count 必须小于完整条数", shown in 1..23)

        // content 与 command 必须一致：卡片画的就是 content 里这些
        val decoded = ImageSearchResult.decode(result.command)
        assertNotNull("command 必须是完整可解析的 JSON", decoded)
        assertEquals(shown, decoded!!.works.size)
        assertTrue(decoded.worksTruncated)
    }
}
