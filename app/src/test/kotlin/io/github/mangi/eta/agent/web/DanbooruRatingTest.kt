package io.github.mangi.eta.agent.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁死 Danbooru 的两个关键决策：
 *
 *  1. **分级默认 general**——R-18 必须显式要求。Danbooru 匿名就能取 explicit，
 *     一旦默认值错成 All，每次搜图都会混进露骨内容。
 *  2. 标题锚定搜索词，避免标题变成与搜索无关的角色名（Safebooru 踩过这个坑）。
 */
class DanbooruRatingTest {

    @Test
    fun unknownOrMissingRatingDefaultsToGeneral() {
        assertEquals(DanbooruSearch.Rating.General, DanbooruSearch.Rating.parse(null))
        assertEquals(DanbooruSearch.Rating.General, DanbooruSearch.Rating.parse(""))
        assertEquals(DanbooruSearch.Rating.General, DanbooruSearch.Rating.parse("whatever"))
    }

    @Test
    fun explicitIsOnlyWhenExplicitlyRequested() {
        assertEquals(DanbooruSearch.Rating.Explicit, DanbooruSearch.Rating.parse("explicit"))
        assertEquals(DanbooruSearch.Rating.Explicit, DanbooruSearch.Rating.parse("e"))
        assertEquals(DanbooruSearch.Rating.Explicit, DanbooruSearch.Rating.parse("R-18"))
        assertEquals(DanbooruSearch.Rating.Explicit, DanbooruSearch.Rating.parse("nsfw"))
    }

    @Test
    fun generalAndSensitiveAndAllParseCorrectly() {
        assertEquals(DanbooruSearch.Rating.General, DanbooruSearch.Rating.parse("general"))
        assertEquals(DanbooruSearch.Rating.General, DanbooruSearch.Rating.parse("g"))
        // Danbooru 没有 safe 档，safe 按 general 处理
        assertEquals(DanbooruSearch.Rating.General, DanbooruSearch.Rating.parse("safe"))
        assertEquals(DanbooruSearch.Rating.Sensitive, DanbooruSearch.Rating.parse("sensitive"))
        assertEquals(DanbooruSearch.Rating.All, DanbooruSearch.Rating.parse("all"))
    }

    @Test
    fun wireValueMatchesDanbooruApi() {
        assertEquals("g", DanbooruSearch.Rating.General.wire)
        assertEquals("s", DanbooruSearch.Rating.Sensitive.wire)
        assertEquals("e", DanbooruSearch.Rating.Explicit.wire)
        assertEquals(null, DanbooruSearch.Rating.All.wire)
    }

    @Test
    fun titleAnchorsToSearchWord() {
        val characters = "belle_(zenless_zone_zero) kafka_(honkai:_star_rail)"
        val title = DanbooruSearch.titleFromCharacters(characters, "kafka_(honkai:_star_rail)", 1L)
        assertTrue("应锚定搜索词，实际：$title", title.contains("kafka", ignoreCase = true))
    }

    @Test
    fun titleFallsBackToFirstCharacterThenId() {
        val fallback = DanbooruSearch.titleFromCharacters("miku_(vocaloid)", "kafka", 2L)
        assertTrue("没有锚点时应取第一个角色，实际：$fallback", fallback.contains("miku", ignoreCase = true))

        assertEquals("Danbooru #3", DanbooruSearch.titleFromCharacters("", "kafka", 3L))
    }
}
