package io.github.mangi.eta.agent.web

import okhttp3.HttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁死「派生变体去重」的请求构造。
 *
 * 背景：Danbooru 上同一张原图的改版／裁剪／差分会被建成 child post（parent_id 非空），
 * 同一个标签搜出来时它们会挤掉真正的独立作品。实测 2026-12-07 第一页 24 条里 11 条是这种变体。
 *
 * 为什么在这里测而不是靠注入假搜索器：DanbooruSearch.search 收的是具体 WebHttpTransport，
 * 没法在不联网的前提下断言最终 URL；把 URL 构造抽成 apiUrl() 就能纯函数验证。
 *
 * 已知局限（不在本测试范围）：同一次上传的连拍（连续 id、彼此无 parent 关联）滤不掉。
 */
class DanbooruVariantsTest {

    private fun tags(url: HttpUrl): String = url.queryParameter("tags").orEmpty()

    private fun url(
        tag: String,
        rating: DanbooruSearch.Rating = DanbooruSearch.Rating.General,
        includeVariants: Boolean = false,
        limit: Int = 24,
        page: Int = 1,
    ) = DanbooruSearch.apiUrl(tag, limit, page, rating, includeVariants)

    @Test
    fun defaultFiltersDerivedVariants() {
        val tags = tags(url("wuthering_waves"))
        assertEquals("wuthering_waves rating:g parent:none", tags)
        assertTrue("默认必须带 parent:none", "parent:none" in tags)
    }

    @Test
    fun includeVariantsKeepsEveryVersion() {
        val tags = tags(url("wuthering_waves", includeVariants = true))
        assertEquals("wuthering_waves rating:g", tags)
        assertFalse("显式要变体时不能加 parent:none", "parent:none" in tags)
    }

    @Test
    fun ratingAndParentFilterCoexist() {
        val tags = tags(url("wuthering_waves", rating = DanbooruSearch.Rating.Explicit))
        assertEquals("wuthering_waves rating:e parent:none", tags)
    }

    @Test
    fun unrestrainedRatingStillFiltersVariants() {
        // Rating.All 不加 rating 词，但变体过滤照旧（这两件事互相独立）。
        assertEquals("wuthering_waves parent:none", tags(url("wuthering_waves", rating = DanbooruSearch.Rating.All)))
    }

    @Test
    fun explicitParentConditionIsNotDuplicated() {
        // 调用方自己写了 parent: 条件时不能再追加 parent:none，否则两个条件互相打架。
        val tags = tags(url("wuthering_waves parent:12345"))
        assertEquals("wuthering_waves parent:12345 rating:g", tags)
        assertFalse("不应重复追加 parent:none", "parent:none" in tags)
    }

    @Test
    fun limitAndPageArePassedThrough() {
        val url = url("wuthering_waves", limit = 999, page = 3)
        assertEquals("limit 必须被 MAX_POSTS 夹住", "24", url.queryParameter("limit"))
        assertEquals("page 原样传（Danbooru 从 1 开始）", "3", url.queryParameter("page"))
    }
}
