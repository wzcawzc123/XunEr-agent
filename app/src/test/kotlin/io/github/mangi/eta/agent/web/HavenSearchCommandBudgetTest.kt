package io.github.mangi.eta.agent.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * video_search 的 command 预算契约。
 *
 * 卡片数据走 `ToolResult.command`，过 IPC 时会被按字符裁到 16000；裁断的 JSON 让 decode
 * 必然失败，卡片**整批静默消失**（用户看到的是「检索服务连不上」，被误判成网络问题）。
 * `per_page` 上限 100 时约 40 条就贴线，所以这里锁住「超预算时按条数裁剪、交出去的始终是
 * 完整 JSON」这条防线——这正是 27984141 为搜图修过的同一类 bug，影片侧此前漏做。
 */
class HavenSearchCommandBudgetTest {

    private fun item(index: Int, titleChars: Int = 40) = HavenItem(
        slug = "slug-$index",
        title = "标题 $index " + "x".repeat(titleChars),
        posterUrl = "https://adultembed.com/media/thumbnails/webp/pz-$index.webp",
        url = "https://adultembed.com/player/embed/$index/",
        sourceId = "adultembed",
        sourceName = "AdultEmbed",
        durationSeconds = 600,
        performers = listOf("演员 A", "演员 B", "演员 C"),
        studio = "片商",
        playable = true,
        viewCount = 1234,
        likeCount = 56,
    )

    @Test
    fun encodeBudgetStaysBelowIpcTruncationLine() {
        assertTrue(HavenSearchResult.MAX_COMMAND_ENCODE_CHARS < 16_000)
    }

    @Test
    fun encode_truncatesItemsInsteadOfEmittingBrokenJson() {
        // 100 条 × 长标题：远超预算，必须裁剪而不是交出半截 JSON
        val items = List(100) { item(it, titleChars = 300) }
        val result = HavenSearchResult(query = "sister", items = items)

        val encoded = result.encode()
        assertTrue(encoded.length <= HavenSearchResult.MAX_COMMAND_ENCODE_CHARS)

        val decoded = HavenSearchResult.decode(encoded)
        assertNotNull("裁剪后必须仍是可解析的完整 JSON", decoded)
        assertTrue(decoded!!.itemsTruncated)
        assertEquals(100, decoded.totalItems)
        assertTrue(decoded.items.isNotEmpty())
        assertTrue(decoded.items.size < items.size)
        // 保留的是前若干条，顺序不变
        assertEquals(items.first().slug, decoded.items.first().slug)
    }

    @Test
    fun encode_keepsNormalResultIntact() {
        // 现状规模（24 条、常规标题长度）不得被裁剪，也不得改变既有 round-trip 行为
        val items = List(24) { item(it) }
        val result = HavenSearchResult(query = "sister", items = items)

        val decoded = HavenSearchResult.decode(result.encode())
        assertNotNull(decoded)
        assertFalse(decoded!!.itemsTruncated)
        assertEquals(0, decoded.totalItems)
        assertEquals(24, decoded.items.size)
        assertEquals(result, decoded)
    }

    @Test
    fun budgeted_isIdempotentForAlreadyTrimmedResult() {
        val items = List(100) { item(it, titleChars = 300) }
        val once = HavenSearchResult(query = "x", items = items).budgeted()
        val twice = once.budgeted()

        assertEquals(once.items.size, twice.items.size)
        assertEquals(once.totalItems, twice.totalItems)
        assertTrue(twice.itemsTruncated)
    }

    @Test
    fun contentTellsModelWhenItemsWereTrimmed() {
        val items = List(100) { item(it, titleChars = 300) }
        val trimmed = HavenSearchResult(query = "x", items = items).budgeted()

        val content = HavenSearch.contentOf(trimmed)
        assertTrue(content.getBoolean("items_truncated"))
        assertEquals(100, content.getInt("total_items"))
        assertEquals(trimmed.items.size, content.getInt("count"))
    }

    @Test
    fun contentOmitsTruncationFieldsWhenNothingWasTrimmed() {
        val content = HavenSearch.contentOf(HavenSearchResult(query = "x", items = List(3) { item(it) }))
        assertFalse(content.has("items_truncated"))
        assertFalse(content.has("total_items"))
    }
}
