package io.github.mangi.eta.agent.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁死 Safebooru 条目的标题与作者生成。
 *
 * 背景：Safebooru 没有作品名字段，tags 是一长串扁平标签（通用词、画师名、别的角色名混在一起）。
 * 曾经的实现取「第一个带括号的标签」，真机上标题变成过 `highres`、`1girl`、
 * 以及完全不相干的角色名（`belle`、`cissia`），卡片看起来像搜错了。
 *
 * 现在的规则：**标题锚定本次搜索词**；锚不到就用第一个非噪音的「角色_(作品)」；再不行用编号。
 * 作者没有就返回空串（卡片侧已有 isNotBlank 判空，不会渲染空作者栏）。
 */
class SafebooruTitleTest {

    @Test
    fun titlePrefersTagMatchingTheSearchWord() {
        // 真实 tags：别的角色 + 本次搜索的角色都在
        val tags = "1girl aria_(human)_(zenless_zone_zero) highres ye_shunguang zenless_zone_zero"
        val title = SafebooruSearch.titleFromTags(tags, "7382360", "ye_shunguang")

        assertTrue("标题应锚定搜索词，实际：$title", title.contains("ye shunguang", ignoreCase = true))
        assertFalse("不应显示别的角色，实际：$title", title.contains("aria"))
    }

    @Test
    fun titleFallsBackToCharacterTagWhenNoAnchorMatch() {
        // 本次搜索的是 ye_shunguang，但这张图 tags 里没有它
        val tags = "1girl highres solo miku_(vocaloid) hatsune_miku"
        val title = SafebooruSearch.titleFromTags(tags, "123", "ye_shunguang")

        assertFalse("不能把通用词当标题，实际：$title", title == "1girl")
        assertTrue("应回退到角色标签，实际：$title", title.contains("miku", ignoreCase = true))
    }

    @Test
    fun titleFallsBackToIdWhenOnlyNoiseTags() {
        val tags = "highres original commentary cover 1girl solo english_text"
        val title = SafebooruSearch.titleFromTags(tags, "456", "ye_shunguang")

        assertEquals("Safebooru #456", title)
    }

    @Test
    fun titleIgnoresArtistPrefixedTags() {
        val tags = "artist:nodati51 highres 1girl"
        val title = SafebooruSearch.titleFromTags(tags, "789", "ye_shunguang")

        assertFalse("画师标签不能当标题，实际：$title", title.contains("nodati", ignoreCase = true))
        assertEquals("Safebooru #789", title)
    }

    @Test
    fun artistIsEmptyWhenTagMissing() {
        // 没有 artist: 前缀就该返回空串，卡片据此不显示作者栏（而不是填假值）
        assertEquals("", SafebooruSearch.artistFromTags("highres ye_shunguang zenless_zone_zero"))
    }

    @Test
    fun artistIsExtractedWhenTagPresent() {
        assertEquals("nodati51", SafebooruSearch.artistFromTags("artist:nodati51 highres ye_shunguang"))
    }
}
