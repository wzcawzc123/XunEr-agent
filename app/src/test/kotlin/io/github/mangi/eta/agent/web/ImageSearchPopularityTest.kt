package io.github.mangi.eta.agent.web

import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁死「作品热度」这条新增数据链：Danbooru 响应 → ImageSearchWork → command → 卡片。
 *
 * 背景（2026-12-07 实测）：Danbooru 默认排序给的是最新上传的图，头部 score 只有个位数；
 * 加 `order:score` 后头部 score=1643 / fav_count=1549，差 183 倍。也就是说「按返回顺序看」
 * 和「按社区评价看」是两批完全不同的图。之前响应里明明有这两个字段，代码却整个丢掉，
 * 卡片只能显示画师名，用户无从判断哪张值得看。
 *
 * 关键约束：新字段必须带默认值，否则
 *  - 11 处测试里的 `ImageSearchWork(...)` 构造会编译失败；
 *  - 历史会话里已存的 command JSON 解不出来（卡片整批消失）。
 */
class ImageSearchPopularityTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** 真机抓到的字段子集（2026-12-07，posts.json），字段名逐字保留。 */
    private fun postsJson(): JSONArray = JSONArray(
        """
        [
          {
            "id": 6516021,
            "score": 1643,
            "fav_count": 1549,
            "up_score": 1645,
            "down_score": -2,
            "rating": "q",
            "image_width": 827,
            "image_height": 1463,
            "large_file_url": "https://cdn.donmai.us/sample/ed/ca/edca9c15683825f5bd9d8e52e5d22c70.jpg",
            "file_url": "https://cdn.donmai.us/original/ed/ca/edca9c15683825f5bd9d8e52e5d22c70.jpg",
            "tag_string_character": "kafka_(honkai:_star_rail)",
            "tag_string_artist": "hews"
          },
          {
            "id": 12715087,
            "score": 9,
            "fav_count": 9,
            "rating": "s",
            "image_width": 3217,
            "image_height": 4500,
            "large_file_url": "https://cdn.donmai.us/sample/5d/46/5d46a65cc5951f53de77c57d304c0630.jpg",
            "file_url": "https://cdn.donmai.us/original/5d/46/5d46a65cc5951f53de77c57d304c0630.jpg",
            "tag_string_character": "kafka_(honkai:_star_rail)",
            "tag_string_artist": "rair"
          }
        ]
        """.trimIndent(),
    )

    // ── 解析层：Danbooru 响应 → ImageSearchWork ─────────────────────────────

    @Test
    fun parse_readsScoreAndFavCount() {
        val works = DanbooruSearch.parseForTest(postsJson(), limit = 24, searchTag = "kafka_(honkai:_star_rail)")
        assertEquals(2, works.size)
        assertEquals(1643, works[0].score)
        assertEquals(1549, works[0].favCount)
        assertEquals(9, works[1].score)
        assertEquals(9, works[1].favCount)
    }

    @Test
    fun parse_defaultsToZeroWhenFieldsMissing() {
        // 老版本响应 / 其它 booru 系源的字段集不含 score、fav_count。
        val minimal = JSONArray(
            """[{"id":1,"large_file_url":"https://cdn.donmai.us/sample/a.jpg",
                 "tag_string_character":"x","tag_string_artist":"y"}]""",
        )
        val works = DanbooruSearch.parseForTest(minimal, limit = 24, searchTag = "x")
        assertEquals(1, works.size)
        assertEquals(0, works[0].score)
        assertEquals(0, works[0].favCount)
        assertFalse("缺字段时不应被判定为有热度", works[0].hasPopularity)
    }

    @Test
    fun hasPopularity_distinguishesSourcesWithoutRatings() {
        val noRating = work(id = "safebooru:1")
        assertFalse(noRating.hasPopularity)

        val withFav = work(id = "danbooru:1", favCount = 1549)
        assertTrue(withFav.hasPopularity)

        // 只有 score 没有 fav（理论上不该出现，但守住判定逻辑）
        val scoreOnly = work(id = "danbooru:2", score = 42)
        assertTrue(scoreOnly.hasPopularity)
    }

    // ── 序列化层：旧数据兼容 ────────────────────────────────────────────────

    @Test
    fun decode_oldCommandWithoutPopularityStillWorks() {
        // 5.17.0 及之前写进 DB 的 command：完全没有 score / favCount 字段。
        val legacy = """
            {"query":"raiden","popular":false,
             "works":[{"id":"danbooru:1","title":"t","artist":"a",
                       "thumbnail":"https://cdn.donmai.us/a.jpg","pages":1}],
             "links":[]}
        """.trimIndent()

        val decoded = ImageSearchResult.decode(legacy)
        assertNotNull("历史会话的旧 command 必须仍可解析", decoded)
        assertEquals(1, decoded!!.works.size)
        assertEquals(0, decoded.works[0].score)
        assertEquals(0, decoded.works[0].favCount)
    }

    @Test
    fun roundTrip_preservesPopularity() {
        val result = ImageSearchResult(
            query = "kafka",
            works = listOf(work(id = "danbooru:6516021", score = 1643, favCount = 1549)),
        )
        val decoded = ImageSearchResult.decode(result.encode())
        assertNotNull(decoded)
        assertEquals(1643, decoded!!.works[0].score)
        assertEquals(1549, decoded.works[0].favCount)
    }

    // ── 预算层：加字段后仍不得触发裁剪 ──────────────────────────────────────

    @Test
    fun commandBudget_stillFitsAfterAddingPopularity() {
        // 24 张常规长度直链 + 两个新字段，必须仍远低于 encode 预算。
        val works = List(24) { index ->
            work(
                id = "danbooru:$index",
                score = 1643,
                favCount = 1549,
                thumbnail = "https://cdn.donmai.us/sample/" + "a".repeat(60) + "/$index.jpg",
            )
        }
        val encoded = ImageSearchResult(query = "kafka", works = works).encode()
        assertTrue(
            "加热度字段后仍须低于 encode 预算，实测余量约 5KB",
            encoded.length <= ImageSearchResult.MAX_COMMAND_ENCODE_CHARS,
        )

        val decoded = ImageSearchResult.decode(encoded)
        assertNotNull(decoded)
        assertFalse("不该触发裁剪", decoded!!.worksTruncated)
        assertEquals(24, decoded.works.size)
    }

    private fun work(
        id: String,
        score: Int = 0,
        favCount: Int = 0,
        thumbnail: String = "https://cdn.donmai.us/sample/a.jpg",
    ) = ImageSearchWork(
        id = id,
        title = "title",
        artist = "artist",
        thumbnail = thumbnail,
        pages = 1,
        width = 827,
        height = 1463,
        sourceUrl = "https://danbooru.donmai.us/posts/1",
        score = score,
        favCount = favCount,
    )
}
